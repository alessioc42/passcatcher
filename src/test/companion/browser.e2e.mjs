// The built extension in headless Chromium and Firefox, against the real Java receiver (phone.mjs) and a
// fake pass issuer on this computer. Run it with ./test-companion-browser.sh.
//
// Not covered, because headless browsers cannot do it:
// - Chromium's permission question cannot be answered without a screen. The unmodified build is tested up to
//   the question there. Firefox's is answered with Deny and Allow.
// - German is checked in Chromium only: Firefox needs a language pack for it.
// - The right-click menu, drag and drop, and in Firefox the button in the toolbar.

import assert from 'node:assert/strict';
import { createHash, randomBytes } from 'node:crypto';
import { cp, mkdtemp, readFile, rm, stat, truncate, writeFile } from 'node:fs/promises';
import { createServer as createSocketServer } from 'node:net';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { after, afterEach, before, describe, test } from 'node:test';

import { findBrowser, launch, sleep, until } from './browser.mjs';
import { HOSTS, MiB, SECRET, makePass, startIssuer } from './issuer.mjs';
import { startPhone } from './phone.mjs';

const BUILD = process.env.PASSCATCHER_EXTENSION_BUILD;
const EVENT = new URL('../resources/fixtures/sample_event_ticket.pkpass', import.meta.url);

const sha256 = (bytes) => createHash('sha256').update(bytes).digest('hex');

// ------------------------------------------------------------------------------------------ page helpers

async function expectStatus(page, state, reason = '', id = 'message') {
  let last;
  await until(async () => {
    last = await page.eval((element) => ({ ...document.getElementById(element).dataset }), id);
    return last.state === state && last.reason === reason;
  }, `status ${state} ${reason}`, 20_000).catch((error) => {
    throw new Error(`${error.message}, it is ${JSON.stringify(last)}`);
  });
}

/** The buttons and fields that the user can see, by id. */
const controls = (page) => page.eval(() => [...document.querySelectorAll('main button, main input, main select')]
  .filter((element) => element.id && element.getClientRects().length).map((element) => element.id));

async function pairWith(page, address, code) {
  await page.fill('#pair-address', address);
  await page.fill('#code', code);
  await page.click('#pair');
}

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
  const extensionPage = await browser.viewer();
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
  // Firefox's own code reports this when background.js asks for a viewer and there is none, although it is caught.
  const nobody = (message) => message.category === 'chrome javascript' && message.text === 'uncaught exception: Object { message }';
  const ours = messages.filter((message) => !message.text.includes('canary-uncaught') && !nobody(message)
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
  // files.test stays without access, and Chromium has none to files.
  manifest.host_permissions = ['https://issuer.test/*'];
  await writeFile(join(copy, 'manifest.json'), JSON.stringify(manifest));
  return copy;
}

// ------------------------------------------------------------------------------------------------- tests

/** The tests of one browser run in order: the first one pairs, the others use that pairing. */
function suite(engine) {
  const firefox = engine === 'firefox';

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
      browser = await launch(engine, { extension: testExtension, hosts: HOSTS, publicSites: [issuer.address] });
    });

    afterEach(() => browser?.closePages());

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

    /** Clicks Send and checks that exactly these bytes arrive. */
    async function deliver(viewer, bytes, note) {
      const before = await offers();
      await expectStatus(viewer, 'ready');
      await viewer.click('#send');
      await expectStatus(viewer, 'sent');
      assert.equal((await received(before)).sha256, sha256(bytes), note);
    }

    async function chooseFile(viewer, name, bytes) {
      const path = join(directory, name);
      if (bytes) await writeFile(path, bytes);
      await viewer.setFiles('#file', [path], '.choose:not([hidden] *, [hidden])');
    }

    /**
     * Gets a pass like a user, from a new tab with the site of the issuer. `link` and `post` ask the server, the
     * others are made in the page, and `revoked` is deleted there at once.
     */
    async function get(from, kind, path, bytes) {
      for (const { id } of await from.pagesAt(`${from.base}viewer.html`)) await from.closeTab(id);
      const site = await from.open(issuer.url('/site'));
      await site.eval((how, href, base64) => {
        const button = Object.assign(document.createElement('button'), { id: 'get', textContent: 'Add to wallet' });
        if (how === 'link') {
          document.body.replaceChildren(Object.assign(document.createElement('a'), { id: 'get', href, textContent: 'Add to wallet' }));
        } else if (how === 'post') {
          const form = Object.assign(document.createElement('form'), { method: 'post', action: href });
          form.append(button);
          document.body.replaceChildren(form);
        } else {
          document.body.replaceChildren(button);
          button.onclick = () => {
            const file = new Blob([Uint8Array.from(atob(base64), (c) => c.charCodeAt(0))]);
            const made = how === 'data' ? `data:application/octet-stream;base64,${base64}` : URL.createObjectURL(file);
            Object.assign(document.createElement('a'), { href: made, download: href.split('/').pop() }).click();
            if (how === 'revoked') URL.revokeObjectURL(made);
          };
        }
      }, kind, issuer.url(path), bytes?.toString('base64') ?? '');
      await site.click('#get');
      return site;
    }

    /** The same, and returns the viewer that opens for it. */
    async function open(kind, path, bytes, from = browser) {
      await get(from, kind, path, bytes);
      const viewer = await from.viewer();
      await until(() => viewer.eval(() => !document.getElementById('card').hidden), 'the pass to show');
      return viewer;
    }

    test('starts with the setup and keeps only a non-extractable key', async () => {
      const viewer = await browser.viewer(); // Opened by the installation.
      assert.equal(await viewer.text('#heading'), 'Connect your phone');
      assert.equal(await viewer.eval(() => document.title), 'PassCatcher');
      assert.deepEqual(await controls(viewer), ['pair-address', 'code', 'pair']);
      const { code } = await phone.ask('code');

      await pairWith(viewer, phone.address, 'nonsense');
      await expectStatus(viewer, 'error', 'invalid_code', 'pair-status');
      expected.push(new RegExp(`127\\.0\\.0\\.1:${phone.port}/pcc1/`));
      const wrong = [...code].map((c) => (c === '-' ? c : c === '7' ? '8' : '7')).join('');
      await pairWith(viewer, phone.address, wrong);
      await expectStatus(viewer, 'error', 'unrecognized', 'pair-status');
      assert.equal((await phone.ask('port')).pairings, 0);

      await viewer.fill('#code', code);
      await viewer.click('#pair');
      await expectStatus(viewer, 'paired');
      assert.equal((await phone.ask('port')).pairings, 1);
      await viewer.click('#settings-open');
      assert.equal(await viewer.eval(() => document.querySelector('#phone-list .muted').textContent), phone.address);

      const data = await stored(viewer);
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

    test('a pass opens by itself, with one thing to do, and is downloaded as well', async () => {
      const event = await readFile(EVENT);
      issuer.offer('/get', event);
      const viewer = await open('link', '/get');
      await expectStatus(viewer, 'ready');
      assert.equal(await viewer.text('#card-title'), 'Winter Synth Live');
      assert.match(await viewer.text('#card-detail'), /from issuer\.test$/);
      assert.deepEqual((await controls(viewer)).filter((id) => !id.startsWith('access')), ['barcode', 'send']);
      assert.match(await viewer.text('#send'), /^Send to ./);
      await deliver(viewer, event);
      assert.deepEqual((await controls(viewer)).filter((id) => !id.startsWith('access')), ['barcode', 'close', 'again']);
      const file = await until(() => stat(join(browser.downloads, 'get.pkpass')).catch(() => stat(join(browser.downloads, 'get'))), 'the download');
      assert.equal(file.size, event.length);
      if (firefox) {
        assert.equal(issuer.requests.filter(({ path }) => path === '/get').length, 1, 'the site is asked once');
        // It opened in the tab of the site, and Back leads there.
        assert.equal(await viewer.text('#close'), 'Back to the website');
        await viewer.click('#close');
        await until(async () => (await browser.pagesAt(issuer.url('/site'))).length === 1, 'the site to come back');
      } else {
        assert.equal(await viewer.text('#close'), 'Close tab');
        await viewer.click('#close').catch(() => {}); // The page goes away during the click.
      }
      await until(async () => (await browser.pagesAt(`${browser.base}viewer.html`)).length === 0, 'the viewer to go');
    });

    test('shows the fields, and the code only after a click', async () => {
      issuer.offer('/get', await readFile(EVENT));
      const viewer = await open('link', '/get');
      const page = () => viewer.eval(() => document.documentElement.outerHTML);
      const real = () => viewer.eval(() => [document.querySelectorAll('#barcode-real path').length, document.getElementById('barcode-real').textContent]);
      assert.equal(await viewer.eval(() => document.getElementById('card-fields').innerText.split(/\s+/).join(' ')), 'SEAT A12 GATE North');
      assert.equal(await viewer.eval(() => document.getElementById('details').hidden), true, 'this pass has no more');
      assert.ok(!(await page()).includes('1234567890'), 'the code is not in the page');
      assert.equal(await viewer.eval(() => document.getElementById('barcode').ariaLabel), 'Show code');
      await viewer.click('#barcode');
      assert.deepEqual(await real(), [1, '1234567890']);
      assert.equal(await viewer.eval(() => document.getElementById('barcode').ariaLabel), 'Hide code');
      await viewer.click('#barcode');
      assert.deepEqual(await real(), [0, '']);
      await viewer.click('#barcode');
      await viewer.eval(() => {
        Object.defineProperty(document, 'hidden', { value: true, configurable: true });
        document.dispatchEvent(new Event('visibilitychange'));
        delete document.hidden;
      });
      assert.deepEqual(await real(), [0, ''], 'hidden again in another tab');

      issuer.offer('/get', await readFile(new URL('../resources/fixtures/generic_github.pkpass', import.meta.url)));
      const second = await open('link', '/get');
      assert.equal(await second.eval(() => document.querySelectorAll('#card-fields div').length), 4);
      assert.equal(await second.eval(() => document.getElementById('details').open), false);
      await second.click('summary');
      assert.match(await second.eval(() => document.getElementById('details-list').innerText), /Manager's Name\s+Paul Bailey/);
      await checkConsole(browser, expected);
    });

    test('a new pass takes the place of the one before, and other files do nothing', async () => {
      await open('link', `/ending-${SECRET}.pkpass`);
      const site = await browser.open(issuer.url('/site'));
      const click = async (path) => {
        await site.eval((href) => {
          document.body.replaceChildren(Object.assign(document.createElement('a'), { id: 'get', href, textContent: 'x' }));
        }, issuer.url(path));
        await site.click('#get');
      };
      await click(`/other-${SECRET}.zip`);
      if (!firefox) await click(`/other-${SECRET}.pdf`); // Firefox would show it in this tab.
      const second = `/permission-second-${SECRET}.pkpass`;
      await click(second);
      await until(async () => {
        const all = await browser.pagesAt(`${browser.base}viewer.html`);
        return all.length === 1 && (await (await browser.attach(all[0].id)).text('#card-title')).startsWith('permission-second');
      }, 'one viewer with the second pass');
      const viewer = await browser.viewer();
      const name = await viewer.text('#name');
      assert.match(name, /^permission-second-.*\.pkpass$/);
      assert.equal(await viewer.eval(() => document.title), `${name} – PassCatcher`);
      await deliver(viewer, issuer.passAt(second));
    });

    if (!firefox) {
      test('the button in the toolbar opens the viewer once', async () => {
        await browser.clickButton();
        const viewer = await browser.viewer();
        assert.equal(await viewer.text('#heading'), 'Ready for your next pass');
        assert.deepEqual(await controls(viewer), ['choose-other', 'access-files']);
        await browser.clickButton();
        await sleep(300);
        assert.equal((await browser.pagesAt(`${browser.base}viewer.html`)).length, 1);
      });
    }

    test('gets passes behind a login with the cookies of the user', async () => {
      await browser.open(issuer.url('/login'));
      for (const path of [`/strict-${SECRET}.pkpass`, `/session-${SECRET}.pkpass`]) {
        const viewer = await open('link', path);
        await deliver(viewer, issuer.passAt(path), path);
        assert.equal(issuer.fetches(path), firefox ? 0 : 1);
      }
    });

    test('links that work once and answers to forms', async () => {
      for (const [kind, path] of [['link', `/once-${SECRET}.pkpass`], ['post', `/post-${SECRET}.pkpass`]]) {
        expected.push(new RegExp(path));
        const viewer = await open(kind, path);
        if (!firefox) {
          // The browser used it up, so the extension gets something else and asks for the file, without trying again.
          await expectStatus(viewer, 'problem', kind === 'link' ? 'not_zip' : 'fetch');
          assert.deepEqual(await controls(viewer), ['choose', 'access-files']);
          assert.equal(issuer.fetches(path), 1);
          const file = join(browser.downloads, path.slice(1));
          await until(() => stat(file), 'the download');
          await viewer.setFiles('#file', [file]);
        }
        await deliver(viewer, issuer.passAt(path), path);
        assert.equal(issuer.requests.filter((request) => request.path === path).length, firefox ? 1 : 2);
      }
    });

    test('files that a page has made itself, as long as they exist', async () => {
      for (const kind of ['blob', 'data']) {
        const pass = makePass();
        const viewer = await open(kind, `/made-${kind}-${SECRET}.pkpass`, pass);
        await deliver(viewer, pass, kind);
        assert.equal(await viewer.text('#close'), 'Close tab', 'it has a tab of its own');
      }
      expected.push(/blob:https:\/\/issuer\.test/);
      const viewer = await open('revoked', `/made-revoked-${SECRET}.pkpass`, makePass());
      await expectStatus(viewer, 'problem', 'fetch');
      assert.ok((await controls(viewer)).includes('choose'));
    });

    test('a page instead of a pass stays visible, and too large passes are refused', async () => {
      await get(browser, 'link', `/wall-${SECRET}.pkpass`);
      await until(async () => (await browser.pagesAt(issuer.url('/wall-'))).length === 1, 'the sign-in page');
      const before = await offers();
      for (const name of ['huge', 'endless']) {
        const viewer = await open('link', `/${name}-${SECRET}.pkpass`);
        await expectStatus(viewer, 'problem', 'too_large');
        assert.ok(!(await controls(viewer)).includes('send'));
      }
      assert.equal(await offers(), before);
    });

    test('waits for the phone, delivers once, and nothing after Stop', async () => {
      const path = `/permission-wait-${SECRET}.pkpass`;
      const viewer = await open('link', path);
      await expectStatus(viewer, 'ready');
      for (const [make, undo, reason] of [['stop', 'start', 'unreachable'], ['busy', 'free', 'busy']]) {
        const before = await offers();
        await phone.ask(make);
        await viewer.click(make === 'stop' ? '#send' : '#again');
        await expectStatus(viewer, 'waiting', reason);
        assert.equal(await offers(), before);
        await phone.ask(undo);
        assert.equal((await received(before)).sha256, sha256(issuer.passAt(path)));
        await expectStatus(viewer, 'sent');
      }
      const before = await offers();
      await phone.ask('stop');
      await viewer.click('#again');
      await expectStatus(viewer, 'waiting', 'unreachable');
      await viewer.click('#stop');
      await expectStatus(viewer, 'ready');
      await phone.ask('start');
      // Nothing can be waited for here. It would retry every 2 seconds, so watch a little longer.
      await sleep(2600);
      assert.equal(await offers(), before);

      // Reloading the page keeps the pass.
      await viewer.eval(() => { setTimeout(() => location.reload()); });
      await sleep(300);
      await deliver(await browser.viewer(), issuer.passAt(path), 'after reloading');
    });

    test('delivers once the address of the phone is corrected', async () => {
      const nobody = `127.0.0.1:${await freePort()}`;
      expected.push(new RegExp(`${nobody.replaceAll('.', '\\.')}/pcc1/`));
      const path = `/permission-address-${SECRET}.pkpass`;
      const viewer = await open('link', path);
      const before = await offers();
      await phone.ask('stop');
      await viewer.click('#send');
      await expectStatus(viewer, 'waiting', 'unreachable');
      assert.ok(!(await controls(viewer)).includes('address'), 'only shown when asked for');
      const correct = async (address) => {
        if (!(await controls(viewer)).includes('address')) await viewer.click('#help');
        await viewer.fill('#address', address);
        await viewer.click('#address-save');
      };
      await correct(nobody);
      await until(async () => (await stored(viewer)).phones[0].address === nobody, 'the wrong address to be saved');
      await phone.ask('start');
      await sleep(2600);
      await expectStatus(viewer, 'waiting', 'unreachable');
      await correct('nowhere');
      assert.equal(await viewer.eval(() => document.getElementById('address-error').hidden), false);
      await correct(phone.address);
      await expectStatus(viewer, 'sent');
      assert.equal((await received(before)).sha256, sha256(issuer.passAt(path)));
      assert.equal((await stored(viewer)).phones[0].address, phone.address);
    });

    test('opens files up to 16 MiB and refuses other files', async () => {
      const viewer = await browser.open(`${browser.base}viewer.html`);
      const before = await offers();
      await chooseFile(viewer, `notes-${SECRET}.pkpass`, Buffer.from(`${SECRET} is not a ZIP`));
      await expectStatus(viewer, 'problem', 'not_zip');
      const large = `too-large-${SECRET}.pkpass`;
      await writeFile(join(directory, large), makePass());
      await truncate(join(directory, large), 16 * MiB + 1);
      await chooseFile(viewer, large);
      await expectStatus(viewer, 'problem', 'too_large');
      assert.equal(await offers(), before);

      const signature = makePass().subarray(0, 4);
      const biggest = Buffer.concat([signature, randomBytes(16 * MiB - signature.length)]);
      await chooseFile(viewer, `biggest-${SECRET}.pkpass`, biggest);
      await deliver(viewer, biggest);
      assert.equal((await phone.ask('port')).filename, `biggest-${SECRET}.pkpass`);
    });

    test('a waiting pass never moves to another phone', async () => {
      const other = await startPhone();
      try {
        expected.push(new RegExp(`127\\.0\\.0\\.1:${other.port}/pcc1/`));
        await browser.open(`${browser.base}viewer.html`);
        let viewer = await browser.viewer();
        await viewer.click('#settings-open');
        await viewer.click('#pair-another');
        await pairWith(viewer, other.address, (await other.ask('code')).code);
        await expectStatus(viewer, 'paired');

        const before = await offers();
        viewer = await open('link', `/permission-phones-${SECRET}.pkpass`);
        await expectStatus(viewer, 'ready');
        assert.equal(await viewer.eval(() => document.getElementById('phone').options.length), 2);
        await other.ask('stop');
        await viewer.click('#send'); // The phone that was connected last.
        await expectStatus(viewer, 'waiting', 'unreachable');

        const { id } = (await stored(viewer)).phones.find((entry) => entry.address === other.address);
        await viewer.click('#settings-open');
        const row = await viewer.eval((address) => [...document.querySelectorAll('#phone-list li')]
          .findIndex((entry) => entry.textContent.includes(address)) + 1, other.address);
        await viewer.click(`#phone-list li:nth-child(${row}) button`);
        await viewer.click(`#phone-list li:nth-child(${row}) button`);
        await until(async () => (await stored(viewer)).phones.every((entry) => entry.id !== id), 'the phone to go');
        await viewer.click('#settings-close');
        await expectStatus(viewer, 'ready');
        await sleep(2600); // Longer than one retry.
        assert.equal(await offers(), before);
      } finally {
        other.stop();
      }
    });

    test('says so when the phone has forgotten this browser, and connects again', async () => {
      const path = `/permission-forgotten-${SECRET}.pkpass`;
      const viewer = await open('link', path);
      await phone.ask('forget');
      await viewer.click('#send');
      await expectStatus(viewer, 'error', 'unrecognized');
      assert.deepEqual((await controls(viewer)).filter((id) => !id.startsWith('access')), ['reconnect']);
      await viewer.click('#reconnect');
      await pairWith(viewer, phone.address, (await phone.ask('code')).code);
      await deliver(viewer, issuer.passAt(path));
      assert.equal((await stored(viewer)).phones.length, 1, 'it takes the place of the old connection');
    });

    test('keeps nothing about a pass in storage or the console', async () => {
      const viewer = await open('link', `/permission-storage-${SECRET}.pkpass`);
      await expectStatus(viewer, 'ready');
      const data = await stored(viewer);
      assert.deepEqual(data.local, {});
      assert.deepEqual(data.web, [0, 0]);
      // In memory: the numbers of the downloads that have been looked at, and the pass while the viewer is open.
      assert.deepEqual(Object.keys(data.session).sort(), ['downloads', 'viewer']);
      assert.doesNotMatch(JSON.stringify(data.session.downloads), new RegExp(`${SECRET}|issuer|wallet`));
      await checkConsole(browser, expected);
      await browser.closePages();
      const later = await browser.open(`${browser.base}viewer.html`);
      assert.deepEqual(Object.keys((await stored(later)).session), ['downloads'], 'forgotten with the viewer');
    });

    test('reloading the viewer keeps the pass, also after the background was stopped', async () => {
      // Firefox has the only copy. Chromium gets the file again, as it did the first time.
      const path = `/${firefox ? 'once' : 'permission'}-reload-${SECRET}.pkpass`;
      let viewer = await open('link', path);
      await expectStatus(viewer, 'ready');
      await browser.stopBackground();
      await viewer.eval(() => { window.old = true; setTimeout(() => location.reload()); });
      await sleep(500);
      viewer = await browser.viewer();
      await until(() => viewer.eval(() => !window.old && !document.getElementById('card').hidden), 'the pass to show again');
      await deliver(viewer, issuer.passAt(path));
      await browser.stopBackground();
      await browser.closePages();
      viewer = await browser.open(`${browser.base}viewer.html`);
      await sleep(300);
      assert.equal(await viewer.eval(() => document.getElementById('card').hidden), true, 'forgotten with the viewer');
    });

    if (firefox) {
      test('private windows have their own viewer, the same phones and their own downloads', async () => {
        const separate = await launch(engine, { extension: testExtension, hosts: HOSTS, publicSites: [issuer.address] });
        try {
          const page = await separate.openPrivateWindow();
          const normal = await separate.open(`${separate.base}viewer.html`);
          await pairWith(normal, phone.address, (await phone.ask('code')).code);
          await expectStatus(normal, 'paired');
          const click = async (path, script) => {
            await page.goto(issuer.url('/site'));
            await page.eval((href, base64) => {
              const link = Object.assign(document.createElement('a'), { id: 'get', href, textContent: 'Add' });
              if (base64) {
                link.href = URL.createObjectURL(new Blob([Uint8Array.from(atob(base64), (c) => c.charCodeAt(0))]));
                link.download = href.split('/').pop();
              }
              document.body.replaceChildren(link);
            }, issuer.url(path), script?.toString('base64') ?? '');
            await page.click('#get');
          };
          const viewers = () => separate.pagesAt(`${separate.base}viewer.html`);

          const name = `permission-private-${SECRET}.pkpass`;
          await click(`/${name}`);
          await until(async () => (await separate.downloadList(true)).includes(name), 'the private download');
          assert.ok(!(await separate.downloadList(false)).includes(name));
          assert.equal(await page.eval(() => browser.extension.inIncognitoContext), true);
          await deliver(page, issuer.passAt(`/${name}`), 'sent from the private window');
          assert.equal(await normal.eval(() => document.getElementById('card').hidden), true, 'not in the normal window');

          // One that the page has made opens in a tab of its own, in the private window too.
          const made = makePass();
          await click(`/made-private-${SECRET}.pkpass`, made);
          const opened = await until(async () => {
            for (const { id } of await viewers()) {
              const viewer = await separate.attach(id);
              if ((await viewer.text('#name')).startsWith('made-private')) return viewer;
            }
            return null;
          }, 'the second viewer');
          assert.equal(await opened.eval(() => browser.extension.inIncognitoContext), true);
          await deliver(opened, made);
          assert.equal(await normal.eval(() => document.getElementById('card').hidden), true);
          const kinds = [];
          for (const { id } of await viewers()) {
            kinds.push(await (await separate.attach(id)).eval(() => [browser.extension.inIncognitoContext, document.title]));
          }
          assert.deepEqual(kinds.map(([isPrivate]) => isPrivate).sort(), [false, true], JSON.stringify(kinds));
        } finally {
          await separate.close();
        }
      });

      test('half a pass is not taken for one, and nothing opens once the user has left', async () => {
        for (const path of ['/broken-length', '/broken-chunked']) {
          const viewer = await open('link', path);
          await expectStatus(viewer, 'problem', 'broken');
        }
        const site = await get(browser, 'link', '/broken-hangs');
        await until(() => issuer.requests.some(({ path }) => path === '/broken-hangs'), 'the request');
        await sleep(300);
        await site.goto(issuer.url('/login'));
        await sleep(1000);
        assert.equal((await browser.pagesAt(issuer.url('/login'))).length, 1);
        assert.equal((await browser.pagesAt(`${browser.base}viewer.html`)).length, 0);
      });
    }

    test('unmodified build asks for the site only when that is clicked', async () => {
      const unmodified = await launch(engine, { extension: join(BUILD, engine), hosts: HOSTS, publicSites: [issuer.address] });
      try {
        let viewer = await unmodified.viewer();
        await pairWith(viewer, phone.address, (await phone.ask('code')).code);
        await expectStatus(viewer, 'paired');
        const granted = async (page) => (await page.eval(async () => (await (globalThis.browser ?? chrome).permissions.getAll()).origins)).sort();
        if (!firefox) {
          await switchFileAccess(unmodified, false);
          viewer = await open('link', `/once-ask-${SECRET}.pkpass`, null, unmodified);
          await expectStatus(viewer, 'ask');
          assert.deepEqual(await controls(viewer), ['allow', 'choose', 'access-files']);
          await viewer.click('#allow').catch(() => {}); // This question cannot be answered without a screen.
          await sleep(300);
          assert.equal(issuer.fetches(`/once-ask-${SECRET}.pkpass`), 0, 'nothing is fetched before the answer');

          // The user switches the access to files on. That starts the extension again.
          for (const { id } of await unmodified.pagesAt(`${unmodified.base}viewer.html`)) await unmodified.closeTab(id);
          await unmodified.open(`${unmodified.base}viewer.html`);
          viewer = await unmodified.viewer();
          await viewer.click('#access-files');
          await until(async () => (await unmodified.tabs()).some(({ url }) => url.startsWith('chrome://extensions/?id=')), 'the setting');
          await switchFileAccess(unmodified, true);
          viewer = await unmodified.viewer(); // It has come back by itself.
          await until(async () => (await controls(viewer)).join() === 'choose-other', 'nothing left to set up');
          await checkConsole(unmodified, []);
          return;
        }
        const path = `/once-ask-${SECRET}.pkpass`;
        viewer = await open('link', path, null, unmodified);
        await expectStatus(viewer, 'ask');
        assert.deepEqual(await controls(viewer), ['allow', 'allow-all', 'choose']);
        await viewer.click('#allow');
        await unmodified.answerPermissionPrompt(false);
        await expectStatus(viewer, 'ask');
        assert.equal(issuer.fetches(path), 0);
        assert.deepEqual(await granted(viewer), []);

        await viewer.click('#allow');
        await unmodified.answerPermissionPrompt(true);
        await expectStatus(viewer, 'problem', 'not_zip'); // The download has used it up.
        assert.equal(issuer.fetches(path), 1);
        assert.deepEqual(await granted(viewer), ['https://issuer.test/*']);
        // From now on, passes of this site open directly.
        const next = `/once-allowed-${SECRET}.pkpass`;
        viewer = await open('link', next, null, unmodified);
        await deliver(viewer, issuer.passAt(next));
        assert.equal(issuer.requests.filter((request) => request.path === next).length, 1);

        await viewer.click('#settings-open');
        await viewer.click('#access-sites');
        await unmodified.answerPermissionPrompt(true);
        await until(async () => (await granted(viewer)).includes('https://*/*'), 'all sites to be allowed');
        const moved = await open('link', `/moved-${SECRET}.pkpass`, null, unmodified);
        await deliver(moved, issuer.passAt(`/target-${SECRET}.pkpass`));
        await checkConsole(unmodified, []);
      } finally {
        await unmodified.close();
      }
    });

    /** What the user does on the page about the extension. It starts the extension again. */
    async function switchFileAccess(from, on) {
      const settings = await from.open('chrome://extensions/');
      await settings.eval(async (extensionId, fileAccess) => {
        // Without this, a restarted unpacked extension stays disabled.
        await chrome.developerPrivate.updateProfileConfiguration({ inDeveloperMode: true });
        await chrome.developerPrivate.updateExtensionConfiguration({ extensionId, fileAccess });
      }, new URL(from.base).host, on);
      await until(() => from.inBackground(async (wanted) => await chrome.extension.isAllowedFileSchemeAccess() === wanted, on), 'the switch to work');
      await settings.close();
    }

    if (!firefox) {
      test('with access to files, every download is read from disk', async () => {
        const reader = await launch(engine, { extension: join(BUILD, engine), hosts: HOSTS, publicSites: [issuer.address] });
        try {
          await pairWith(await reader.viewer(), phone.address, (await phone.ask('code')).code);
          await expectStatus(await reader.viewer(), 'paired');
          for (const kind of ['link', 'post', 'blob', 'revoked', 'data']) {
            const path = `/${kind === 'link' ? 'once' : 'post'}-${kind}-disk-${SECRET}.pkpass`;
            const pass = ['link', 'post'].includes(kind) ? issuer.passAt(path) : makePass();
            await deliver(await open(kind, path, pass, reader), pass, kind);
            assert.equal(issuer.fetches(path), 0, 'the site is not asked again');
          }
          const viewer = await open('link', `/huge-${SECRET}.pkpass`, null, reader);
          await expectStatus(viewer, 'problem', 'too_large');
        } finally {
          await reader.close();
        }
      });

      test('shows German pages without missing strings', async () => {
        const messages = JSON.parse(await readFile(join(BUILD, engine, '_locales/de/messages.json'), 'utf8'));
        const german = await launch(engine, { extension: testExtension, language: 'de' });
        try {
          const viewer = await german.viewer();
          const shown = await viewer.eval(() => ({
            lang: document.documentElement.lang,
            heading: document.getElementById('heading').textContent,
            texts: [...document.querySelectorAll('[data-i18n]')].map((node) => [node.dataset.i18n, node.textContent]),
          }));
          assert.equal(shown.lang, 'de');
          assert.equal(shown.heading, messages.setupHeading.message);
          assert.ok(shown.texts.length > 10);
          for (const [key, text] of shown.texts) assert.equal(text, messages[key].message, key);

          // Texts that only code asks for.
          const missing = await viewer.eval((keys) => keys.filter((key) => {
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
