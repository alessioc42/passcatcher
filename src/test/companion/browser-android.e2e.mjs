// The complete path: the built extension in a real browser, a download, and the installed development app on
// an emulator. Run it with ./test-companion-browser.sh --emulator.
import assert from 'node:assert/strict';
import { cp, mkdtemp, readFile, rm, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { after, before, describe, test } from 'node:test';

import { PHONE, newCode, openReceiver, prepare, see, shell, startReceiver, tap } from './adb.mjs';
import { findBrowser, launch, until } from './browser.mjs';
import { HOSTS, startIssuer } from './issuer.mjs';

const fixture = (name) => readFile(new URL(`../resources/fixtures/${name}`, import.meta.url));
const texts = (node) => node.all.map((n) => n.text).filter(Boolean);
const status = (page, state) => page.waitFor((wanted) => document.getElementById('status').dataset.state === wanted,
  [state], `status ${state}`, 20_000);

before(prepare);

for (const engine of ['chromium', 'firefox']) {
  describe(engine, { timeout: 100_000 }, () => {
    const name = `Real ${engine} ${process.pid}`;
    let directory;
    let issuer;
    let browser;

    before(async () => {
      assert.ok(findBrowser(engine), `No ${engine} found`);
      directory = await mkdtemp(join(tmpdir(), 'passcatcher-e2e-'));
      issuer = await startIssuer(directory);
      // As in browser.e2e.mjs: a copy that already has access to the issuer.
      const extension = join(directory, 'extension');
      await cp(join(process.env.PASSCATCHER_EXTENSION_BUILD, engine), extension, { recursive: true });
      const manifest = JSON.parse(await readFile(join(extension, 'manifest.json'), 'utf8'));
      manifest.host_permissions = ['https://issuer.test/*'];
      await writeFile(join(extension, 'manifest.json'), JSON.stringify(manifest));
      browser = await launch(engine, { extension, hosts: HOSTS });
    });

    after(async () => {
      await browser?.close();
      issuer?.stop();
      if (directory) await rm(directory, { recursive: true, force: true });
    });

    test('pair, download, send, confirm, import', async () => {
      await openReceiver();
      const popup = await browser.openPopup();
      await popup.fill('#pair-address', PHONE);
      await popup.fill('#code', await newCode());
      await popup.fill('#browser-name', name);
      await popup.click('#pair');
      await status(popup, 'paired');
      await see(new RegExp(`^${name} is paired\\.$`));

      await browser.closePopup();
      issuer.offer('/get', await fixture('sample_event_ticket.pkpass'));
      const site = await browser.open(issuer.url('/site'));
      await site.eval((href) => {
        document.body.replaceChildren(Object.assign(document.createElement('a'), { id: 'get', href, textContent: 'Add to wallet' }));
      }, issuer.url('/get'));
      await site.click('#get');
      const opened = await browser.popup(); // By itself.
      await status(opened, 'idle');
      await opened.click('#send');
      await status(opened, 'sent');

      const shown = texts(await see(/^Import this pass\?$/));
      assert.ok(shown.includes(`Sent by ${name}`), shown.join('|'));
      const title = shown[shown.indexOf(`Sent by ${name}`) + 1];
      await tap(/^Import$/);
      await see(/^← Back$/);
      assert.ok(texts(await see(/^← Back$/)).includes(title), `details of ${title}`);
    });

    test('a pass waits in the browser until the phone listens again', async () => {
      const page = await browser.findPopup() || await browser.openPopup();
      await page.click('#other');
      await page.fill('#link', (await fixture('google_wallet_event.url')).toString().trim());
      await page.click('#send');
      await status(page, 'waiting'); // The import closed the receive sheet.
      await browser.closePopup();
      await shell('input keyevent KEYCODE_BACK');
      await startReceiver(); // Its address may be gone before anyone can read it: the browser is quick.
      await see(/^Import this pass\?$/);
      await status(await browser.openPopup(), 'sent');
      await tap(/^Import$/);
      await see(/^← Back$/);
      await see(/^Fixture Cinema Night$/);
    });

    test('a removed browser is told so', async () => {
      await shell('input keyevent KEYCODE_BACK');
      await openReceiver();
      await tap(new RegExp(`^Remove ${name}$`));
      await until(async () => !texts(await see(/./)).includes(name), 'the browser to leave the list');
      const page = await browser.findPopup() || await browser.openPopup();
      await page.click('#again');
      await status(page, 'error');
      assert.equal(await page.eval(() => document.getElementById('status').dataset.reason), 'unrecognized');
      await tap(/^Close$/);
    });
  });
}
