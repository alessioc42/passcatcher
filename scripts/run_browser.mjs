// Used by run-browser.sh: serves the website, opens its test page in a visible browser with the unpacked extension
// and waits until the browser is closed.
import { spawn } from 'node:child_process';
import { createHash } from 'node:crypto';
import { existsSync, mkdirSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { findBrowser } from '../src/test/companion/browser.mjs';

const [engine, extension, profile, ...extra] = process.argv.slice(2);
const binary = findBrowser(engine);
if (!binary) {
  console.error(`ERROR: ${engine} not found. Set ${engine === 'chromium' ? 'CHROME' : 'FIREFOX'} to its binary.`);
  process.exit(1);
}

const TEST_PAGE = 'test-interactions/';
let website;
const testPage = await startWebsite();
if (testPage) extra.unshift(testPage);

const args = engine === 'chromium'
  ? [`--user-data-dir=${profile}`, `--load-extension=${extension}`, '--no-first-run', '--no-default-browser-check', ...extra]
  : ['--no-remote', '--profile', profile, '--remote-debugging-port', '0', ...extra];
if (engine === 'chromium' && !existsSync(join(profile, 'Default/Preferences'))) {
  // Without developer mode, Chromium disables the extension when its access to file URLs is switched.
  // Chromium derives the ID of an unpacked extension from its path.
  const id = createHash('sha256').update(extension).digest('hex').slice(0, 32)
    .replace(/./g, (digit) => 'abcdefghijklmnop'[parseInt(digit, 16)]);
  mkdirSync(join(profile, 'Default'), { recursive: true });
  writeFileSync(join(profile, 'Default/Preferences'), JSON.stringify({
    extensions: { ui: { developer_mode: true }, pinned_extensions: [id] },
  }));
}
if (engine === 'firefox') {
  if (!existsSync(join(profile, 'prefs.js'))) {
    // Pins the extension. Only in a new profile, so that the toolbar can be changed afterwards.
    const layout = {
      placements: {
        'nav-bar': ['back-button', 'forward-button', 'stop-reload-button', 'urlbar-container', 'downloads-button',
          'unified-extensions-button', 'companion_passcatcher_alessioc42_dev-browser-action'],
      },
      currentVersion: 28,
    };
    writeFileSync(join(profile, 'prefs.js'),
      `user_pref("browser.uiCustomization.state", ${JSON.stringify(JSON.stringify(layout))});\n`);
  }
  // Firefox forgets a temporary add-on when it closes. These keep its data, so the pairing survives.
  writeFileSync(join(profile, 'user.js'), `
user_pref("extensions.webextensions.keepStorageOnUninstall", true);
user_pref("extensions.webextensions.keepUuidOnUninstall", true);
user_pref("browser.shell.checkDefaultBrowser", false);
user_pref("browser.aboutwelcome.enabled", false);
user_pref("datareporting.policy.dataSubmissionEnabled", false);
`);
}

const browser = spawn(binary, args, { stdio: ['ignore', 'ignore', 'pipe'] });
const fail = (message) => {
  console.error(`ERROR: ${message}`);
  process.exitCode = 1;
  browser.kill();
};
browser.on('error', (error) => fail(error.message));
browser.on('exit', (code) => {
  process.exitCode ||= code ?? 0;
  website?.kill();
});
// browser.mjs ends this process on Ctrl+C.
process.on('exit', () => browser.kill());

let log = '';
let installing = engine !== 'firefox';
browser.stderr.setEncoding('utf8');
browser.stderr.on('data', (chunk) => {
  if (installing) return;
  log += chunk;
  const address = /WebDriver BiDi listening on (ws:\/\/\S+)/.exec(log)?.[1];
  if (!address) return;
  installing = true;
  install(address).then(ready, (error) => fail(`Cannot install the extension: ${error.message}`));
});
if (engine === 'chromium') ready();

function ready() {
  console.log(`${binary} with ${extension}`);
  if (testPage) console.log(`Test page: ${testPage}`);
  console.log('Close the browser or press Ctrl+C to stop. After changing the extension, start this again.');
}

/** Returns the address of the test page. Uses a development server that is already running, or starts one. */
async function startWebsite() {
  const usual = `http://localhost:4321/${TEST_PAGE}`;
  const running = await fetch(usual, { signal: AbortSignal.timeout(3000) }).then((answer) => answer.text(), () => '');
  if (running.includes('Test interactions – PassCatcher')) return usual;

  const root = fileURLToPath(new URL('../website/', import.meta.url));
  website = spawn(process.execPath, [join(root, 'node_modules/astro/astro.js'), 'dev'], {
    cwd: root, stdio: ['ignore', 'pipe', 'pipe'], env: { ...process.env, ASTRO_TELEMETRY_DISABLED: '1', NO_COLOR: '1' },
  });
  process.on('exit', () => website.kill());
  let output = '';
  const address = await new Promise((resolve) => {
    const timer = setTimeout(resolve, 30_000);
    const done = (value) => { clearTimeout(timer); resolve(value); };
    for (const stream of [website.stdout, website.stderr]) {
      stream.setEncoding('utf8').on('data', (chunk) => {
        output = (output + chunk).slice(-10_000);
        // Another port if 4321 is taken.
        const found = /http:\/\/localhost:\d+\//.exec(output)?.[0];
        if (found) done(found);
      });
    }
    website.on('error', () => done());
    website.on('exit', () => done());
  });
  if (address) return address + TEST_PAGE;
  website.kill();
  console.error(`${output}\nWARNING: the website did not start. Opening the browser without the test page.`);
  return null;
}

/** Does the same as "Load Temporary Add-on" in about:debugging. */
async function install(address) {
  const socket = new WebSocket(`${address}/session`);
  await new Promise((resolve, reject) => {
    socket.onopen = resolve;
    socket.onerror = () => reject(new Error(`no connection to ${address}`));
  });
  const send = (id, method, params) => new Promise((resolve, reject) => {
    socket.addEventListener('message', ({ data }) => {
      const answer = JSON.parse(data);
      if (answer.id !== id) return;
      if (answer.type === 'error') reject(new Error(answer.message));
      else resolve(answer.result);
    });
    socket.send(JSON.stringify({ id, method, params }));
  });
  await send(1, 'session.new', { capabilities: {} });
  await send(2, 'webExtension.install', { extensionData: { type: 'path', path: extension } });
  await send(3, 'session.end', {});
  socket.close();
}
