// The built extension in headless Chromium and Firefox, against the real Java receiver (phone.mjs) and a
// fake pass issuer on this computer. Run it with ./test-companion-browser.sh.
//
// Not covered, because headless browsers cannot do it:
// - Chromium's permission question cannot be answered without a screen. The unmodified build is tested up to
//   the question there. Firefox's is answered with Deny and Allow.
// - German is checked in Chromium only: Firefox needs a language pack for it.
// - The right-click menu, drag and drop, and a popup that closes because the user clicks elsewhere. The tests
//   close it themselves.

import assert from 'node:assert/strict';
import { createHash, randomBytes } from 'node:crypto';
import { cp, mkdtemp, readFile, rm, stat, truncate, writeFile } from 'node:fs/promises';
import { createServer as createSocketServer } from 'node:net';
import { tmpdir } from 'node:os';
import { basename, join } from 'node:path';
import { after, afterEach, before, describe, test } from 'node:test';

import { findBrowser, launch, sleep, until } from './browser.mjs';
import { HOSTS, MiB, SECRET, makePass, startIssuer } from './issuer.mjs';
import { startPhone } from './phone.mjs';

const BUILD = process.env.PASSCATCHER_EXTENSION_BUILD;

const sha256 = (bytes) => createHash('sha256').update(bytes).digest('hex');

// ------------------------------------------------------------------------------------------ page helpers

const status = (page, id = 'status') => page.eval((element) => ({ ...document.getElementById(element).dataset }), id);

async function expectStatus(page, state, reason = '', id = 'status') {
  let last;
  await until(async () => {
    last = await status(page, id);
    return last.state === state && last.reason === reason;
  }, `status ${state} ${reason}`, 20_000).catch((error) => {
    throw new Error(`${error.message}, it is ${JSON.stringify(last)}`);
  });
}

const visible = (page, id) => page.eval((elementId) => document.getElementById(elementId).getClientRects().length > 0, id);

async function pairWith(page, address, code) {
  await page.fill('#pair-address', address);
  await page.fill('#code', code);
  await page.click('#pair');
}

/** Discards everything that waits in the background, from inside the popup. */
const discardAll = (page) => page.eval(() => new Promise((resolve) => {
  const port = (globalThis.browser ?? chrome).runtime.connect({ name: 'tab' });
  port.onMessage.addListener((state) => {
    if (!state.items.length) resolve(port.disconnect());
    else port.postMessage({ do: 'remove', id: state.items[0].id });
  });
}));

/** What the extension has stored, read from inside one of its pages. */
const stored = (page) => page.eval(async () => {
  const api = globalThis.browser ?? globalThis.chrome;
  const database = await new Promise((resolve) => {
    indexedDB.open('passcatcher-companion').onsuccess = (event) => resolve(event.target.result);
  });
  const phones = await new Promise((resolve) => {
    database.transaction('phones').objectStore('phones').getAll().onsuccess = (event) => resolve(event.target.result);
  });
  const exported = [];
  for (const { key } of phones) exported.push(await crypto.subtle.exportKey('raw', key).then(() => 'exported', () => 'refused'));
  const names = (await indexedDB.databases()).map((entry) => entry.name);
  database.close();
  return {
    databases: names,
    stores: [...database.objectStoreNames],
    phones: phones.map(({ key, ...rest }) => ({
      ...rest, key: { isCryptoKey: key instanceof CryptoKey, extractable: key.extractable },
    })),
    exported,
    local: await api.storage.local.get(null),
    session: await api.storage.session.get(null),
    web: [localStorage.length, sessionStorage.length],
  };
});

/**
 * Console errors are only allowed where the browser reports a request that a test made fail on purpose, and
 * nothing about a pass may be written by the extension.
 */
async function checkConsole(browser, expected) {
  const extensionPage = await browser.popup();
  // Canaries: an empty result would prove nothing if a console were not collected.
  await extensionPage.eval(() => {
    console.log('canary-page');
    setTimeout(() => { throw new Error('canary-uncaught'); });
  });
  await browser.logInBackground('canary-background');
  const canaries = ['canary-page', 'canary-uncaught', 'canary-background'];
  const messages = await until(async () => {
    const all = await browser.console();
    return canaries.every((canary) => all.some((message) => message.text.includes(canary))) && all;
  }, 'the consoles of pages and background to be collected');

  // Firefox also reports problems of its own components here. Those that name none of ours are left out.
  const related = [browser.base, ...HOSTS, '127.0.0.1'];
  const ours = messages.filter((message) => !message.text.includes('canary-uncaught')
    && (browser.engine === 'chromium' || !message.url || related.some((part) => `${message.url} ${message.text}`.includes(part))));
  const deliberate = (message) => message.kind === 'browser'
    && expected.some((pattern) => pattern.test(`${message.url} ${message.text}`));
  assert.deepEqual(ours.filter((message) => message.level === 'error' && !deliberate(message)), [], 'console errors');
  assert.deepEqual(ours.filter((message) => !deliberate(message)
    && (message.kind === 'script' ? `${message.url} ${message.text}` : message.text).includes(SECRET)), [],
  'pass data in the console');
}

async function freePort() {
  const server = createSocketServer();
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  const { port } = server.address();
  await new Promise((resolve) => server.close(resolve));
  return port;
}

/** A copy of the build that already has access to the issuer, as if the user had allowed it. */
async function withAccess(engine, directory) {
  const copy = join(directory, 'extension');
  await cp(join(BUILD, engine), copy, { recursive: true });
  const manifest = JSON.parse(await readFile(join(copy, 'manifest.json'), 'utf8'));
  // files.test stays without access.
  manifest.host_permissions = ['https://issuer.test/*'];
  await writeFile(join(copy, 'manifest.json'), JSON.stringify(manifest));
  return copy;
}

// ------------------------------------------------------------------------------------------------- tests

/** The tests of one browser run in order: the first one pairs, the others use that pairing. */
function suite(engine) {
  describe(engine, { concurrency: false, timeout: 90_000 }, () => {
    let directory;
    let issuer;
    let phone;
    let browser;
    let testExtension;
    const expected = [];

    before(async () => {
      directory = await mkdtemp(join(tmpdir(), 'passcatcher-e2e-'));
      issuer = await startIssuer(directory);
      phone = await startPhone();
      testExtension = await withAccess(engine, directory);
      browser = await launch(engine, { extension: testExtension, hosts: HOSTS });
    });

    afterEach(async () => {
      if (!browser) return;
      await discardAll(await browser.findPopup() || await browser.openPopup());
      await browser.closePages();
    });

    after(async () => {
      await browser?.close();
      phone?.stop();
      issuer?.stop();
      if (directory) await rm(directory, { recursive: true, force: true });
    });

    const offers = async () => (await phone.ask('port')).offers;

    /** Waits for the phone to have been offered exactly one thing more, and returns what it saw. */
    async function received(previous) {
      const seen = await until(async () => {
        const answer = await phone.ask('port');
        return answer.offers > previous && answer;
      }, 'the phone to be offered something');
      assert.equal(seen.offers, previous + 1);
      return seen;
    }

    /** The tab in which files are chosen, opened from the popup, which closes. */
    async function fileTab(popup) {
      const known = new Set((await browser.tabs()).map((tab) => tab.id));
      // Its page goes away during the click, which may look like an error.
      const problem = await popup.click('#choose').then(() => null, (error) => error);
      const tab = await browser.newPage(`${browser.base}popup.html?file=`, known).catch((error) => {
        throw new Error(`${error.message}, the click: ${problem?.message ?? 'worked'}`);
      });
      await tab.waitFor(() => document.getElementById('source').getClientRects().length, [], 'the file field');
      await until(async () => !await browser.findPopup(), 'the popup to close');
      return tab;
    }

    async function chooseFile(tab, name, bytes) {
      const path = join(directory, name);
      await writeFile(path, bytes);
      await tab.setFiles('#file', [path]);
    }

    /** The popup with a link that is ready to be sent. The phone gets it as text. */
    async function readyToSend() {
      await browser.closePopup();
      const popup = await browser.openPopup();
      if (await visible(popup, 'other')) await popup.click('#other');
      const text = `https://wallet.example/save/${SECRET}?token=${randomBytes(8).toString('hex')}`;
      await popup.fill('#link', text);
      return { popup, text };
    }

    async function sendLink(path) {
      const popup = await browser.openPopup();
      await popup.fill('#link', issuer.url(path));
      await popup.click('#send');
      return popup;
    }

    async function downloadedFile(name) {
      const path = join(browser.downloads, name);
      await until(() => stat(path), `the download ${name}`);
      return path;
    }

    /** Clicks a link on the issuer's site, like a user who downloads something. */
    async function download(site, path) {
      await browser.closePopup();
      await site.goto(issuer.url('/site'));
      await site.eval((href) => {
        const link = Object.assign(document.createElement('a'), { id: 'get', href, textContent: 'Add to wallet' });
        document.body.replaceChildren(link);
      }, issuer.url(path));
      await site.click('#get');
    }

    /**
     * Downloads something that has no address to fetch it from again: `post` answers a form, the others are made
     * in the page. `revoked` is deleted by the page at once.
     */
    async function awkwardDownload(from, site, kind, path, bytes) {
      await from.closePopup();
      await site.goto(issuer.url('/site'));
      await site.eval((how, action, base64) => {
        const button = Object.assign(document.createElement('button'), { id: 'get', textContent: 'Get' });
        if (how === 'post') {
          const form = Object.assign(document.createElement('form'), { method: 'post', action });
          form.append(button);
          document.body.replaceChildren(form);
          return;
        }
        document.body.replaceChildren(button);
        button.onclick = () => {
          const text = atob(base64);
          const file = new Blob([Uint8Array.from(text, (c) => c.charCodeAt(0))]);
          const href = how === 'data' ? `data:application/octet-stream;base64,${base64}` : URL.createObjectURL(file);
          Object.assign(document.createElement('a'), { href, download: action.split('/').pop() }).click();
          if (how === 'revoked') URL.revokeObjectURL(href);
        };
      }, kind, issuer.url(path), bytes.toString('base64'));
      await site.click('#get');
      const popup = await from.popup();
      await popup.waitFor(() => document.getElementById('status')?.dataset.state, [], 'the popup to show something');
      return popup;
    }

    /** Downloads a pass and returns the popup that opens for it. */
    async function catchDownload(site, path) {
      await download(site, path);
      const popup = await browser.popup();
      await popup.waitFor(() => document.getElementById('status')?.dataset.state, [], 'the popup to show something');
      return popup;
    }

    async function completedDownloads(page, count) {
      let seen = [];
      await until(async () => {
        seen = await page.eval(async () => (await (globalThis.browser ?? chrome).downloads.search({}))
          .map((item) => `${new URL(item.url).pathname} ${item.state} ${item.error ?? ''}`));
        return seen.length >= count && seen.every((line) => line.includes(' complete '));
      }, `${count} finished downloads`).catch((error) => {
        throw new Error(`${error.message}, there are: ${seen.join(', ')}`);
      });
    }

    const choices = (page) => page.eval(() => [...document.querySelectorAll('#items .choice-name')].map((node) => node.textContent));

    test('pairs in the popup and keeps only a non-extractable key', async () => {
      let popup = await browser.openPopup();
      const { code } = await phone.ask('code');
      assert.equal(await visible(popup, 'send'), false, 'nothing can be sent without a phone');

      await pairWith(popup, phone.address, 'nonsense');
      await expectStatus(popup, 'error', 'invalid_code', 'pair-status');
      expected.push(new RegExp(`127\\.0\\.0\\.1:${phone.port}/pcc1/`));
      const wrong = [...code].map((c) => (c === '-' ? c : c === '7' ? '8' : '7')).join('');
      await pairWith(popup, phone.address, wrong);
      await expectStatus(popup, 'error', 'unrecognized', 'pair-status');
      assert.equal((await phone.ask('port')).pairings, 0);

      // Looking something up elsewhere closes the popup.
      await browser.closePopup();
      popup = await browser.openPopup();
      await popup.waitFor((address) => document.getElementById('pair-address').value === address, [phone.address], 'the address to be kept');
      await popup.fill('#code', code);
      await popup.click('#pair');
      await expectStatus(popup, 'paired');
      assert.equal((await phone.ask('port')).pairings, 1);
      await popup.click('#manage');
      assert.equal(await popup.eval(() => document.querySelector('#phone-list [id^="address-"]').value), phone.address);

      const data = await stored(popup);
      assert.deepEqual(data.databases, ['passcatcher-companion']);
      assert.deepEqual(data.stores, ['phones']);
      assert.equal(data.phones.length, 1);
      assert.deepEqual(data.phones[0].key, { isCryptoKey: true, extractable: false });
      assert.deepEqual(data.exported, ['refused']);
      assert.deepEqual(Object.keys(data.phones[0]).sort(), ['address', 'createdAt', 'id', 'key', 'name']);
      assert.deepEqual(data.local, {});
      assert.deepEqual(data.session, {});
      assert.deepEqual(data.web, [0, 0]);
    });

    test('the popup opens for each pass download and lists them, none for a ZIP or PDF', async () => {
      const site = await browser.blank();
      let popup = await catchDownload(site, '/get');
      await expectStatus(popup, 'idle');
      assert.equal(await popup.text('#item-detail'), 'From issuer.test');
      await download(site, `/other-${SECRET}.zip`);
      await download(site, `/other-${SECRET}.pdf`);
      // Download events are handled one after another: with the next pass, the others have been judged.
      popup = await catchDownload(site, `/ending-${SECRET}.pkpass`);
      await completedDownloads(popup, 4);
      assert.equal((await choices(popup)).length, 2);
      assert.equal((await choices(popup))[1], `ending-${SECRET}.pkpass`);
      assert.equal((await browser.tabs()).filter(({ url }) => url.startsWith(`${browser.base}popup.html?`)).length, 0, 'no tabs');
      await until(async () => await browser.badge() === '2', 'the badge to count');

      // The new one is selected. Sending one does not touch the other.
      for (const path of [`/ending-${SECRET}.pkpass`, '/get']) {
        const before = await offers();
        if (path === '/get') await popup.click('#items label:first-of-type');
        await expectStatus(popup, 'idle');
        await popup.click('#send');
        await expectStatus(popup, 'sent');
        assert.equal((await received(before)).sha256, sha256(issuer.passAt(path)));
      }
      assert.equal(await browser.badge(), '');
      assert.ok((await stat(join(browser.downloads, `ending-${SECRET}.pkpass`))).size, 'downloaded to the test folder');
    });

    test('fetches passes behind a login with the cookies of the user', async () => {
      const site = await browser.open(issuer.url('/login'));
      for (const path of [`/strict-${SECRET}.pkpass`, `/session-${SECRET}.pkpass`]) {
        const before = await offers();
        const popup = await catchDownload(site, path);
        await popup.click('#send');
        await expectStatus(popup, 'sent');
        assert.equal((await received(before)).sha256, sha256(issuer.passAt(path)), path);
        assert.equal(issuer.fetches(path), 1);
      }
    });

    test('asks for the file after a redirect to a host without access', async () => {
      const before = await offers();
      expected.push(new RegExp(`/target-${SECRET}\\.pkpass`));
      const popup = await sendLink(`/moved-${SECRET}.pkpass`);
      await expectStatus(popup, 'pick', 'fetch');
      assert.equal(issuer.fetches(`/moved-${SECRET}.pkpass`), 1);
      assert.equal(await offers(), before);
      assert.equal(await visible(popup, 'choose'), true);
      assert.equal(await visible(popup, 'send'), false);
      assert.equal(await browser.badge(), '!');

      // A caught download knows where the redirect ended, so the popup would ask for that host instead.
      const caught = await catchDownload(await browser.blank(), `/moved-${SECRET}.pkpass`);
      await expectStatus(caught, 'idle');
      assert.match(await caught.text('#items label:last-of-type'), /files\.test/);
    });

    test('never fetches a single-use link twice', async () => {
      // Sent from a link: the bytes are kept, so sending again needs no second request.
      const path = `/once-link-${SECRET}.pkpass`;
      let before = await offers();
      const popup = await sendLink(path);
      await expectStatus(popup, 'sent');
      assert.equal((await received(before)).sha256, sha256(issuer.passAt(path)));
      before = await offers();
      await popup.click('#again');
      assert.equal((await received(before)).sha256, sha256(issuer.passAt(path)));
      assert.equal(issuer.requests.filter((request) => request.path === path).length, 1);

      // Caught download: the browser used the link up, so the extension gets a page and asks for the file.
      const used = `/once-download-${SECRET}.pkpass`;
      before = await offers();
      const caught = await catchDownload(await browser.blank(), used);
      await caught.click('#send');
      await expectStatus(caught, 'pick', 'not_zip');
      await completedDownloads(caught, 1);
      assert.equal(issuer.fetches(used), 1);
      assert.equal(await offers(), before);

      // The downloaded file is what the user then chooses.
      const tab = await fileTab(caught);
      await expectStatus(tab, 'pick', 'not_zip');
      await tab.setFiles('#file', [await downloadedFile(basename(used))]);
      await expectStatus(tab, 'idle');
      await tab.click('#send');
      await expectStatus(tab, 'sent');
      assert.equal((await received(before)).sha256, sha256(issuer.passAt(used)));
      assert.equal(issuer.fetches(used), 1);
    });

    test('reads files that a page has made itself, as long as they exist', async () => {
      const site = await browser.blank();
      for (const kind of ['blob', 'data']) {
        const before = await offers();
        const pass = makePass();
        const popup = await awkwardDownload(browser, site, kind, `/made-${kind}-${SECRET}.pkpass`, pass);
        await expectStatus(popup, 'idle');
        await popup.click('#send');
        await expectStatus(popup, 'sent');
        assert.equal((await received(before)).sha256, sha256(pass), kind);
      }
      const before = await offers();
      for (const kind of ['revoked', 'post']) {
        expected.push(new RegExp(`/post-${SECRET}\\.pkpass|blob:https://issuer\\.test`));
        const popup = await awkwardDownload(browser, site, kind, `/post-${SECRET}.pkpass`, makePass());
        await popup.click('#send');
        await expectStatus(popup, 'pick', 'fetch');
        assert.equal(await visible(popup, 'choose'), true);
        assert.equal(await visible(popup, 'file-hint'), false, 'this build cannot be given access to files');
        await popup.click('#remove');
      }
      assert.equal(await offers(), before);
    });

    test('asks for the file when the site sends a login page, too much or an error', async () => {
      const before = await offers();
      expected.push(new RegExp(`/gone-${SECRET}\\.pkpass`));
      for (const [name, reason] of [['wall', 'not_zip'], ['huge', 'too_large'], ['endless', 'too_large'], ['gone', 'fetch']]) {
        const path = `/${name}-${SECRET}.pkpass`;
        const popup = await sendLink(path);
        await expectStatus(popup, 'pick', reason);
        assert.equal(issuer.fetches(path), 1, name);
        await popup.click('#remove');
        await expectStatus(popup, 'idle');
        await browser.closePopup();
      }
      assert.equal(await offers(), before);
    });

    test('goes on after the popup has closed and delivers once', async () => {
      for (const [make, undo, reason] of [['stop', 'start', 'unreachable'], ['busy', 'free', 'busy']]) {
        const before = await offers();
        const { popup, text } = await readyToSend();
        await phone.ask(make);
        await popup.click('#send');
        await expectStatus(popup, 'waiting', reason);
        await browser.closePopup();
        assert.equal(await browser.badge(), '1');
        assert.equal(await offers(), before);
        await phone.ask(undo);
        assert.equal((await received(before)).text, text);
        await until(async () => await browser.badge() === '✓', 'the badge to say that it was sent');

        const again = await browser.openPopup();
        await expectStatus(again, 'sent');
        assert.equal(await browser.badge(), '');
        assert.equal(await visible(again, 'cancel'), false, 'nothing is left to retry');
        await again.click('#again');
        assert.equal((await received(before + 1)).text, text);
        await expectStatus(again, 'sent');
      }
    });

    test('delivers nothing after Cancel', async () => {
      const before = await offers();
      const { popup } = await readyToSend();
      await phone.ask('stop');
      await popup.click('#send');
      await expectStatus(popup, 'waiting', 'unreachable');
      await popup.click('#cancel');
      await expectStatus(popup, 'idle', 'cancelled');
      await phone.ask('start');
      // Nothing can be waited for here. It would retry every 2 seconds, so watch a little longer.
      await sleep(2600);
      assert.equal(await offers(), before);
      await expectStatus(popup, 'idle', 'cancelled');
    });

    test('delivers once the address of the phone is corrected', async () => {
      const before = await offers();
      const nobody = `127.0.0.1:${await freePort()}`;
      expected.push(new RegExp(`${nobody.replaceAll('.', '\\.')}/pcc1/`));
      const first = await browser.openPopup();
      await first.click('#manage');
      await first.fill('#phone-list [id^="address-"]', nobody);
      await first.click('#back');
      const { popup, text } = await readyToSend();
      await popup.click('#send');
      await expectStatus(popup, 'waiting', 'unreachable');
      await popup.fill('#address', 'nowhere');
      assert.equal(await visible(popup, 'address-error'), true);
      await popup.fill('#address', phone.address);
      await expectStatus(popup, 'sent');
      assert.equal((await received(before)).text, text);
      assert.equal((await stored(popup)).phones[0].address, phone.address);
    });

    test('sends picked files up to 16 MiB and pasted links, and refuses other files', async () => {
      const tab = await fileTab(await browser.openPopup());
      let before = await offers();

      await chooseFile(tab, `notes-${SECRET}.pkpass`, Buffer.from(`${SECRET} is not a ZIP`));
      await expectStatus(tab, 'pick', 'not_zip');
      const large = join(directory, `too-large-${SECRET}.pkpass`);
      await writeFile(large, makePass());
      await truncate(large, 16 * MiB + 1);
      await tab.setFiles('#file', [large]);
      await expectStatus(tab, 'pick', 'too_large');
      assert.equal(await tab.eval(() => document.getElementById('send').disabled), true);
      assert.equal(await offers(), before);

      const signature = makePass().subarray(0, 4);
      const biggest = Buffer.concat([signature, randomBytes(16 * MiB - signature.length)]);
      await chooseFile(tab, `biggest-${SECRET}.pkpass`, biggest);
      await expectStatus(tab, 'idle');
      await tab.click('#send');
      await expectStatus(tab, 'sent');
      let seen = await received(before);
      assert.equal(seen.sha256, sha256(biggest));
      assert.equal(seen.filename, `biggest-${SECRET}.pkpass`);

      before = await offers();
      const { popup, text } = await readyToSend();
      await popup.click('#send');
      await expectStatus(popup, 'sent');
      seen = await received(before);
      assert.equal(seen.text, text);
    });

    test('the tab for choosing a file stays with its pass, whatever else happens', async () => {
      const first = await sendLink(`/wall-${SECRET}.pkpass`);
      await expectStatus(first, 'pick', 'not_zip');
      const tab = await fileTab(first);
      await chooseFile(tab, 'notes.txt', Buffer.from('not a pass'));
      await expectStatus(tab, 'pick', 'not_zip');
      assert.equal(await tab.text('#item-name'), `wall-${SECRET}.pkpass`);

      // Another pass is downloaded meanwhile.
      await download(await browser.blank(), `/ending-${SECRET}.pkpass`);
      const popup = await browser.popup();
      await tab.waitFor(() => document.querySelectorAll('#items input').length === 2, [], 'both passes');
      const chosen = makePass();
      await chooseFile(tab, 'mine.pkpass', chosen);
      await expectStatus(tab, 'idle');
      const [mine, other] = await choices(tab);
      assert.equal(mine, 'mine.pkpass');
      assert.match(other, /^ending-/); // The browser may have added a number.
      const before = await offers();
      await tab.click('#send');
      await expectStatus(tab, 'sent');
      assert.equal((await received(before)).sha256, sha256(chosen));

      // Discarding it shows the empty form, not the other pass.
      await tab.click('#remove');
      await expectStatus(tab, 'idle');
      assert.equal(await visible(tab, 'link'), true);
      if (await browser.findPopup()) await expectStatus(popup, 'idle');
    });

    test('a waiting pass never moves to another phone', async () => {
      const other = await startPhone();
      try {
        expected.push(new RegExp(`127\\.0\\.0\\.1:${other.port}/pcc1/`));
        const before = await offers();
        const { popup, text } = await readyToSend();
        await phone.ask('stop');
        await popup.click('#send');
        await expectStatus(popup, 'waiting', 'unreachable');

        // Usually a new phone is preselected, but not while something is on its way.
        await popup.click('#manage');
        await popup.click('#pair-another');
        await pairWith(popup, other.address, (await other.ask('code')).code);
        await popup.waitFor(() => document.querySelectorAll('#phones input').length === 2, [], 'both phones to be listed');
        await expectStatus(popup, 'waiting', 'unreachable');
        await phone.ask('start');
        await expectStatus(popup, 'sent');
        assert.equal((await received(before)).text, text);
        assert.equal((await other.ask('port')).offers, 0);

        // Removing the phone it is meant for ends the transfer.
        const { popup: second } = await readyToSend();
        await other.ask('stop');
        await second.click('#send');
        await expectStatus(second, 'waiting', 'unreachable');
        const { id } = (await stored(second)).phones.find((entry) => entry.address === other.address);
        const remove = `li:has([id="name-${id}"]) button`;
        await second.click('#manage');
        await second.click(remove);
        await second.click(remove);
        await second.waitFor(() => document.querySelectorAll('#phone-list li').length === 1, [], 'the phone to go');
        await second.click('#back');
        await expectStatus(second, 'idle');
        await sleep(2600); // Longer than one retry.
        assert.equal(await offers(), before + 1);
        await expectStatus(second, 'idle');
      } finally {
        other.stop();
      }
    });

    test('says so when the phone has forgotten this browser', async () => {
      const before = await offers();
      const { popup } = await readyToSend();
      await phone.ask('forget');
      await popup.click('#send');
      await expectStatus(popup, 'error', 'unrecognized');
      assert.equal(await visible(popup, 'retry'), true);
      assert.equal(await offers(), before);
      assert.equal((await stored(popup)).phones.length, 1, 'the key is kept');
    });

    test('keeps nothing about a pass in storage or the console', async () => {
      const { popup } = await readyToSend();
      await popup.click('#send'); // Something is held while looking.
      await expectStatus(popup, 'error', 'unrecognized');
      const data = await stored(popup);
      assert.deepEqual(data.local, {});
      assert.deepEqual(data.web, [0, 0]);
      // Only the numbers of the downloads that have been looked at, and that there is something.
      assert.deepEqual(Object.keys(data.session).sort(), ['downloads', 'keeping']);
      assert.equal(data.session.keeping, true);
      assert.doesNotMatch(JSON.stringify(data.session), new RegExp(`${SECRET}|issuer|wallet`));
      await checkConsole(browser, expected);
    });

    test('unmodified build asks for the site only when Send is clicked', async () => {
      const unmodified = await launch(engine, { extension: join(BUILD, engine), hosts: HOSTS });
      try {
        const popup = await unmodified.openPopup();
        await pairWith(popup, phone.address, (await phone.ask('code')).code);
        await expectStatus(popup, 'paired');
        const granted = (page) => page.eval(async () => (await (globalThis.browser ?? chrome).permissions.getAll()).origins);
        const path = `/permission-${engine}-${SECRET}.pkpass`;
        const before = await offers();

        await popup.fill('#link', issuer.url(path));
        const atFirst = engine === 'chromium' ? ['file:///*'] : [];
        assert.deepEqual(await granted(popup), atFirst);
        if (engine === 'chromium') {
          // This browser closes the popup for its question, which cannot be answered without a screen.
          await popup.click('#send').catch(() => {});
          await until(async () => !await unmodified.findPopup(), 'the question to close the popup');
          assert.equal(await unmodified.badge(), '1');
          // The popup cannot open next to the question, but its page can be looked at in a tab.
          const reopened = await unmodified.open(`${unmodified.base}popup.html`);
          await expectStatus(reopened, 'asking');
          for (const id of ['send', 'choose', 'cancel']) assert.equal(await visible(reopened, id), true, id);
          assert.deepEqual(await granted(reopened), atFirst);
          assert.equal(issuer.fetches(path), 0, 'nothing is fetched before the answer');
          assert.equal(await offers(), before);
        } else {
          await popup.click('#send');
          await expectStatus(popup, 'asking');
          assert.equal(issuer.fetches(path), 0, 'nothing is fetched before the answer');
          await unmodified.answerPermissionPrompt(false);
          await expectStatus(popup, 'pick', 'denied');
          assert.equal(issuer.fetches(path), 0);
          assert.deepEqual(await granted(popup), []);

          // Asked again, and this time the popup closes before the answer.
          await popup.click('#send');
          await expectStatus(popup, 'asking');
          await unmodified.closePopup();
          await unmodified.answerPermissionPrompt(true);
          assert.equal((await received(before)).sha256, sha256(issuer.passAt(path)));
          assert.equal(issuer.fetches(path), 1);
          const again = await unmodified.popup(); // It has come back by itself.
          await expectStatus(again, 'sent');
          assert.deepEqual(await granted(again), ['https://issuer.test/*']);
        }
        await checkConsole(unmodified, []);
      } finally {
        await unmodified.close();
      }
    });

    if (engine === 'chromium') {
      test('reads finished downloads from disk if the user allows it, and says how if not', async () => {
        const reader = await launch(engine, { extension: join(BUILD, engine), hosts: HOSTS });
        try {
          let popup = await reader.openPopup();
          await pairWith(popup, phone.address, (await phone.ask('code')).code);
          await expectStatus(popup, 'paired');
          const site = await reader.blank();
          for (const kind of ['link', 'post', 'blob', 'revoked', 'data']) {
            const before = await offers();
            const path = `/${kind === 'link' ? 'once' : 'post'}-${kind}-disk-${SECRET}.pkpass`;
            const pass = ['blob', 'revoked', 'data'].includes(kind) ? makePass() : issuer.passAt(path);
            if (kind === 'link') {
              await reader.closePopup();
              await site.goto(issuer.url('/site'));
              await site.eval((href) => {
                document.body.replaceChildren(Object.assign(document.createElement('a'), { id: 'get', href, textContent: 'Get' }));
              }, issuer.url(path));
              await site.click('#get');
              popup = await reader.popup();
              await popup.waitFor(() => document.getElementById('status')?.dataset.state, [], 'the popup to show something');
            } else popup = await awkwardDownload(reader, site, kind, path, pass);
            await expectStatus(popup, 'idle');
            await popup.click('#send'); // Would close the popup if it asked for access.
            await expectStatus(popup, 'sent');
            assert.equal((await received(before)).sha256, sha256(pass), kind);
            assert.equal(issuer.fetches(path), 0, 'the site is not asked again');
          }

          // The user switches it off. This restarts the extension.
          const settings = await reader.open('chrome://extensions/');
          const id = new URL(reader.base).host;
          await settings.eval(async (extensionId) => {
            // Without this, a restarted unpacked extension stays disabled.
            await chrome.developerPrivate.updateProfileConfiguration({ inDeveloperMode: true });
            await chrome.developerPrivate.updateExtensionConfiguration({ extensionId, fileAccess: false });
          }, id);
          await until(async () => {
            const page = await reader.open(`${reader.base}popup.html`);
            return page.eval(async () => !await chrome.extension.isAllowedFileSchemeAccess()).finally(() => page.close());
          }, 'the switch to work');
          popup = await awkwardDownload(reader, site, 'post', `/post-off-${SECRET}.pkpass`, makePass());
          assert.equal(await visible(popup, 'file-hint'), false, 'the site may still have it');
          await popup.close();
          const tab = await reader.open(`${reader.base}popup.html`);
          await tab.waitFor(() => document.getElementById('status')?.dataset.state === 'idle', [], 'the pass');
          await tab.eval(() => new Promise((resolve) => {
            const port = chrome.runtime.connect({ name: 'tab' });
            port.onMessage.addListener(({ items: [item] }) => {
              if (item.state === 'idle') port.postMessage({ do: 'start', id: item.id });
              else if (item.state === 'asking') port.postMessage({ do: 'denied', origin: item.origin });
              else if (item.state === 'pick') resolve(port.disconnect());
            });
          }));
          await expectStatus(tab, 'pick', 'denied');
          assert.equal(await visible(tab, 'file-hint'), true);
          await tab.click('#file-access').catch(() => {});
          await until(async () => (await reader.tabs()).some(({ url }) => url === `chrome://extensions/?id=${id}`), 'the settings');
        } finally {
          await reader.close();
        }
      });

      test('shows German pages without missing strings', async () => {
        const messages = JSON.parse(await readFile(join(BUILD, engine, '_locales/de/messages.json'), 'utf8'));
        const german = await launch(engine, { extension: testExtension, language: 'de' });
        try {
          const popup = await german.openPopup();
          const shown = await popup.waitFor(() => document.documentElement.lang && document.getElementById('heading').textContent && {
            lang: document.documentElement.lang,
            title: document.title,
            heading: document.getElementById('heading').textContent,
            texts: [...document.querySelectorAll('[data-i18n]')].map((node) => [node.dataset.i18n, node.textContent]),
            labels: [...document.querySelectorAll('[data-i18n-label]')].map((node) => [node.dataset.i18nLabel, node.ariaLabel]),
          });
          assert.equal(shown.lang, 'de');
          assert.ok(shown.title);
          assert.equal(shown.heading, messages.pairHeading.message);
          assert.ok(shown.texts.length > 10 && shown.labels.length > 1);
          for (const [key, text] of [...shown.texts, ...shown.labels]) assert.equal(text, messages[key].message, key);

          // Texts that only code asks for.
          const missing = await popup.eval((keys) => keys.filter((key) => {
            const text = chrome.i18n.getMessage(key, ['x', 'y']);
            return !text || text.includes('$');
          }), Object.keys(messages));
          assert.deepEqual(missing, []);
        } finally {
          await german.close();
        }
      });
    }
  });

  // Browsers stop a background that was idle for 30 seconds. Chromium only looks every 30 seconds. The pass is not
  // being sent, because the requests for that could keep the background running as well. Runs next to the tests
  // above, in browsers of its own.
  test(`${engine} keeps a pass without any window`, { timeout: 120_000 }, async () => {
    const directory = await mkdtemp(join(tmpdir(), 'passcatcher-e2e-'));
    const phone = await startPhone();
    // Creating the menu entry at the first start also keeps Chromium's worker running for minutes.
    const withoutMenu = join(directory, 'extension');
    await cp(join(BUILD, engine), withoutMenu, { recursive: true });
    const script = await readFile(join(withoutMenu, 'background.js'), 'utf8');
    const line = '\nensureMenu();\n';
    assert.ok(script.includes(line));
    await writeFile(join(withoutMenu, 'background.js'), script.replace(line, '\n'));
    const [browser, idle] = await Promise.all([0, 1].map(() => launch(engine, {
      extension: withoutMenu, watchBackground: false,
    })));
    try {
      const tab = await browser.open(`${browser.base}popup.html?file=`);
      await pairWith(tab, phone.address, (await phone.ask('code')).code);
      await expectStatus(tab, 'paired');
      const pass = makePass();
      const path = join(directory, 'kept.pkpass');
      await writeFile(path, pass);
      await tab.setFiles('#file', [path]);
      await until(() => visible(tab, 'item'), 'the file to be taken');
      await tab.close();
      await sleep(62_000);
      // The control: with nothing to keep, the same extension has been stopped by now.
      assert.equal(await idle.backgroundRuns(), false, 'this browser stops an idle background');
      assert.equal(await browser.backgroundRuns(), true);

      const again = await browser.openPopup();
      await expectStatus(again, 'idle');
      assert.equal(await again.text('#item-name'), 'kept.pkpass');
      await again.click('#send');
      await expectStatus(again, 'sent');
      assert.equal((await phone.ask('port')).sha256, sha256(pass));
    } finally {
      await browser.close();
      await idle.close();
      phone.stop();
      await rm(directory, { recursive: true, force: true });
    }
  });
}

describe('companion extension', { concurrency: true }, () => {
  for (const engine of ['chromium', 'firefox']) {
    if (findBrowser(engine)) suite(engine);
    else if (process.env.PASSCATCHER_ALLOW_MISSING) test(engine, { skip: 'browser not found' }, () => {});
    else {
      test(engine, () => assert.fail(`No ${engine} found. Set ${engine === 'chromium' ? 'CHROME' : 'FIREFOX'}`
        + ' or pass --allow-missing.'));
    }
  }
});
