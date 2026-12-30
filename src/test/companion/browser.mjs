// A small driver for headless Chromium (DevTools protocol) and Firefox (WebDriver BiDi), with only what
// the companion browser tests need. Both give the same Browser and Page objects. Node built-ins only.

import { spawn } from 'node:child_process';
import { createHash, randomUUID } from 'node:crypto';
import { accessSync, constants, readdirSync, readFileSync } from 'node:fs';
import { mkdir, mkdtemp, rm, writeFile } from 'node:fs/promises';
import { homedir, tmpdir } from 'node:os';
import { delimiter, join } from 'node:path';

export const sleep = (millis) => new Promise((resolve) => setTimeout(resolve, millis));

/** Calls `check` until it returns something truthy, and returns that. */
export async function until(check, what, timeout = 15_000) {
  const end = Date.now() + timeout;
  for (;;) {
    let last;
    try {
      const value = await check();
      if (value) return value;
    } catch (error) {
      last = error;
    }
    if (Date.now() > end) throw new Error(`Timed out waiting for ${what}${last ? `: ${last.message}` : ''}`);
    await sleep(50);
  }
}

// ---------------------------------------------------------------------------------------------- binaries

const executable = (path) => {
  try {
    accessSync(path, constants.X_OK);
    return true;
  } catch {
    return false;
  }
};

const onPath = (names) => names.flatMap((name) => (process.env.PATH ?? '').split(delimiter).map((dir) => join(dir, name)))
  .find(executable);

function playwrightChromium() {
  const root = join(homedir(), '.cache/ms-playwright');
  let versions = [];
  try {
    versions = readdirSync(root).map((name) => /^chromium-(\d+)$/.exec(name)).filter(Boolean)
      .sort((a, b) => b[1] - a[1]);
  } catch {
    return undefined;
  }
  return versions.flatMap(([name]) => ['chrome-linux64', 'chrome-linux'].map((dir) => join(root, name, dir, 'chrome')))
    .find(executable);
}

/** The browser binary, or undefined. CHROME and FIREFOX override the search. */
export function findBrowser(engine) {
  const variable = engine === 'chromium' ? 'CHROME' : 'FIREFOX';
  if (process.env[variable]) return executable(process.env[variable]) ? process.env[variable] : undefined;
  // Branded Chrome no longer accepts --load-extension, so it is not looked for.
  return engine === 'chromium' ? playwrightChromium() ?? onPath(['chromium', 'chromium-browser']) : onPath(['firefox']);
}

// ------------------------------------------------------------------------------------------- processes

const running = new Set();

/** Kills the whole process group that was started here, and nothing else. */
function killGroup(child, signal) {
  try {
    process.kill(-child.pid, signal);
  } catch {
    // Already gone.
  }
}

process.on('exit', () => running.forEach((child) => killGroup(child, 'SIGKILL')));
for (const signal of ['SIGINT', 'SIGTERM']) process.once(signal, () => process.exit(1));

/** Starts a browser and resolves once `pattern` appears in its output, with the match. */
function start(binary, args, { env, pattern, output }) {
  const child = spawn(binary, args, { detached: true, stdio: ['ignore', 'pipe', 'pipe'], env: { ...process.env, ...env } });
  running.add(child);
  const exited = new Promise((resolve) => child.on('exit', resolve));
  const stop = async () => {
    killGroup(child, 'SIGTERM');
    const timer = setTimeout(() => killGroup(child, 'SIGKILL'), 3000);
    await exited;
    clearTimeout(timer);
    killGroup(child, 'SIGKILL');
    // Helper processes of the group may outlive the parent for a moment.
    await until(() => {
      try {
        process.kill(-child.pid, 0);
        return false;
      } catch {
        return true;
      }
    }, 'the browser processes to end', 5000);
    running.delete(child);
  };
  return new Promise((resolve, reject) => {
    let all = '';
    const timer = setTimeout(() => stop().then(() => reject(new Error(`${binary} did not start:\n${all}`))), 30_000);
    for (const stream of [child.stdout, child.stderr]) {
      stream.setEncoding('utf8');
      stream.on('data', (chunk) => {
        output?.(chunk);
        if (all.length > 20_000) return;
        all += chunk;
        const match = pattern.exec(all);
        if (match) {
          clearTimeout(timer);
          resolve({ match, stop });
        }
      });
    }
    child.on('error', reject);
    child.on('exit', (code) => reject(new Error(`${binary} exited with ${code}:\n${all}`)));
  });
}

// --------------------------------------------------------------------------------------------- protocol

/** JSON commands and events over one WebSocket. `sessionId` is only used by the DevTools protocol. */
async function connect(url) {
  const socket = new WebSocket(url);
  await new Promise((resolve, reject) => {
    socket.onopen = resolve;
    socket.onerror = () => reject(new Error(`Cannot connect to ${url}`));
  });
  const waiting = new Map();
  const listeners = [];
  let next = 0;
  socket.onmessage = ({ data }) => {
    const message = JSON.parse(data);
    const pending = waiting.get(message.id);
    if (!pending) {
      listeners.forEach((listener) => listener(message.method, message.params, message.sessionId));
      return;
    }
    waiting.delete(message.id);
    if (message.error) {
      pending.reject(new Error(`${pending.method}: ${message.error.message ?? message.error} ${message.message ?? ''}`));
    } else {
      pending.resolve(message.result);
    }
  };
  socket.onclose = () => {
    waiting.forEach((pending) => pending.reject(new Error(`${pending.method}: connection closed`)));
    waiting.clear();
  };
  return {
    send(method, params = {}, sessionId) {
      const id = ++next;
      return new Promise((resolve, reject) => {
        const timer = setTimeout(() => reject(new Error(`${method}: no answer`)), 30_000);
        const done = (settle) => (value) => {
          clearTimeout(timer);
          settle(value);
        };
        waiting.set(id, { method, resolve: done(resolve), reject: done(reject) });
        socket.send(JSON.stringify({ id, method, params, sessionId }));
      });
    },
    on: (listener) => listeners.push(listener),
    close: () => socket.close(),
  };
}

/** Runs `fn(...args)` in the page and brings the result back as JSON. */
const expression = (fn, args) => `(async () => JSON.stringify(await (${fn})(...${JSON.stringify(args)}) ?? null))()`;

// ------------------------------------------------------------------------------------------------ pages

/** What both engines share. Subclasses provide eval, goto, mouse, keys, insert, setFiles, front and close. */
class Page {
  /** Waits for `fn` to return something truthy. */
  waitFor(fn, args = [], what = String(fn), timeout) {
    return until(() => this.eval(fn, ...args), what, timeout);
  }

  /** A real click with the mouse, so that the page sees a user gesture. */
  async click(selector) {
    await this.front();
    // The popup may still be changing its size, so the place must stay the same for a moment.
    const point = await this.waitFor(async (css) => {
      const find = () => {
        const element = document.querySelector(css);
        if (!element || element.disabled || element.getClientRects().length === 0) return null;
        element.scrollIntoView({ block: 'center' });
        const box = element.getBoundingClientRect();
        const place = { x: Math.round(box.x + box.width / 2), y: Math.round(box.y + box.height / 2) };
        return element.contains(document.elementFromPoint(place.x, place.y)) ? place : null;
      };
      const before = JSON.stringify([find(), innerWidth, innerHeight]);
      await new Promise((resolve) => setTimeout(resolve, 60));
      const place = find();
      return JSON.stringify([place, innerWidth, innerHeight]) === before ? place : null;
    }, [selector], `${selector} to be clickable`);
    await this.mouse(point);
  }

  /** Replaces the value of a field by typing or pasting, then leaves the field. */
  async fill(selector, text) {
    await this.front();
    await this.waitFor((css) => {
      const element = document.querySelector(css);
      if (!element || element.getClientRects().length === 0) return false;
      element.focus();
      element.select();
      return true;
    }, [selector], `${selector} to be editable`);
    await this.insert(text);
    await this.eval(() => document.activeElement?.blur());
  }

  text(selector) {
    return this.eval((css) => document.querySelector(css)?.textContent ?? null, selector);
  }
}

class ChromiumPage extends Page {
  constructor(cdp, target, session) {
    super();
    Object.assign(this, { cdp, target, session });
  }

  command(method, params) {
    return this.cdp.send(method, params, this.session);
  }

  async eval(fn, ...args) {
    const { result, exceptionDetails } = await this.command('Runtime.evaluate',
      { expression: expression(fn, args), awaitPromise: true, returnByValue: true });
    if (exceptionDetails) throw new Error(exceptionDetails.exception?.description ?? exceptionDetails.text);
    return JSON.parse(result.value);
  }

  async goto(url) {
    // Marks the old document: it may have the same address as the new one.
    await this.eval(() => { window.leaving = true; });
    await this.command('Page.navigate', { url });
    await this.waitFor((expected) => !window.leaving && location.href.split('#')[0] === expected.split('#')[0]
      && document.readyState === 'complete', [url], `${url} to load`);
  }

  async mouse({ x, y }) {
    for (const type of ['mousePressed', 'mouseReleased']) {
      await this.command('Input.dispatchMouseEvent', { type, x, y, button: 'left', clickCount: 1 });
    }
  }

  async insert(text) {
    if (text) {
      await this.command('Input.insertText', { text });
      return;
    }
    for (const type of ['keyDown', 'keyUp']) {
      await this.command('Input.dispatchKeyEvent', { type, key: 'Delete', code: 'Delete', windowsVirtualKeyCode: 46 });
    }
  }

  async setFiles(selector, files) {
    const { root } = await this.command('DOM.getDocument');
    const { nodeId } = await this.command('DOM.querySelector', { nodeId: root.nodeId, selector });
    await this.command('DOM.setFileInputFiles', { nodeId, files });
  }

  front() {
    return this.cdp.send('Target.activateTarget', { targetId: this.target });
  }

  close() {
    return this.cdp.send('Target.closeTarget', { targetId: this.target });
  }
}

class FirefoxPage extends Page {
  constructor(bidi, context, chrome) {
    super();
    Object.assign(this, { bidi, context, chrome });
  }

  async eval(fn, ...args) {
    const reply = await this.bidi.send('script.evaluate',
      { expression: expression(fn, args), target: { context: this.context }, awaitPromise: true });
    if (reply.type === 'exception') throw new Error(reply.exceptionDetails.text);
    return JSON.parse(reply.result.value);
  }

  async goto(url) {
    await this.bidi.send('browsingContext.navigate', { context: this.context, url, wait: 'complete' });
  }

  async act(source) {
    await this.bidi.send('input.performActions', { context: this.context, actions: [source] });
  }

  async mouse({ x, y }) {
    await this.act({ type: 'pointer', id: 'mouse', actions: [
      { type: 'pointerMove', x, y }, { type: 'pointerDown', button: 0 }, { type: 'pointerUp', button: 0 }] });
  }

  async insert(text) {
    // U+E017 is the Delete key.
    await this.act({ type: 'key', id: 'keys', actions: [...(text || '\uE017')]
      .flatMap((value) => [{ type: 'keyDown', value }, { type: 'keyUp', value }]) });
  }

  /** The protocol may not set files on extension pages, so this clicks the field and answers the file dialog. */
  async setFiles(selector, [file]) {
    await this.chrome.eval(mockFilePicker, file);
    await this.click(selector);
    await this.chrome.waitFor(() => window.filePicked, [], 'the file dialog');
  }

  async front() {
    // Extension pages are "privileged" to the protocol, which then refuses this. Input reaches them anyway.
    await this.bidi.send('browsingContext.activate', { context: this.context }).catch(() => {});
  }

  close() {
    return this.bidi.send('browsingContext.close', { context: this.context });
  }
}

// --------------------------------------------------------------------------------------------- browsers

/**
 * `messages` collects what reaches a console: `{kind, level, text, url}`, where `kind` is `script` for
 * console calls and uncaught errors and `browser` for what the browser itself reports, such as failed requests.
 */
class Browser {
  messages = [];

  /** The open tabs whose URL starts with `prefix`. */
  async pagesAt(prefix) {
    return (await this.tabs()).filter((tab) => tab.url.startsWith(prefix));
  }

  /** Waits for a tab that is not in `known`, and returns its page. */
  async newPage(prefix, known = new Set()) {
    const tab = await until(async () => (await this.pagesAt(prefix)).find((found) => !known.has(found.id)),
      `a new tab at ${prefix}`);
    return this.attach(tab.id);
  }

  async open(url) {
    const page = await this.blank();
    await page.goto(url);
    return page;
  }

  /** Everything that has reached a console so far. */
  async console() {
    return this.messages;
  }

  /** The page of the popup, which opens by itself or with openPopup(). */
  popup() {
    return until(() => this.findPopup(), 'the popup');
  }

  /** Leaves one new, empty tab and no popup. */
  async closePages() {
    await this.closePopup();
    const old = await this.tabs();
    await this.blank(); // First, or the browser would quit with its last tab.
    for (const { id } of old) await this.closeTab(id).catch(() => {}); // It may be closing already.
    await until(async () => (await this.tabs()).every((tab) => old.every(({ id }) => id !== tab.id)), 'tabs to close');
  }
}

/** The ID that Chromium gives an unpacked extension, from its path. */
const unpackedId = (path) => [...createHash('sha256').update(path).digest('hex').slice(0, 32)]
  .map((digit) => String.fromCharCode('a'.charCodeAt(0) + parseInt(digit, 16))).join('');

class Chromium extends Browser {
  engine = 'chromium';
  sessions = new Map();

  static async launch({ binary, directory, extension, downloads, hosts, language, watchBackground }) {
    const browser = new Chromium();
    browser.watched = watchBackground ? ['page', 'service_worker'] : ['page'];
    const profile = join(directory, 'profile');
    await mkdir(join(profile, 'Default'), { recursive: true });
    await writeFile(join(profile, 'Default/Preferences'), JSON.stringify({
      download: { default_directory: downloads, prompt_for_download: false },
      safebrowsing: { enabled: false },
    }));
    const { match, stop } = await start(binary, [
      '--headless=new', '--no-first-run', '--no-default-browser-check', `--user-data-dir=${profile}`,
      `--disable-extensions-except=${extension}`, `--load-extension=${extension}`, '--remote-debugging-port=0',
      // Test profile only: the fake issuer has a throwaway certificate and two made-up names.
      '--ignore-certificate-errors', `--host-resolver-rules=${hosts.map((host) => `MAP ${host} 127.0.0.1`).join(', ')}`,
      '--no-proxy-server', '--password-store=basic', '--disable-background-networking', '--disable-component-update',
      `--lang=${language}`, 'about:blank',
    ], { env: { HOME: directory, TMPDIR: directory, LANGUAGE: language }, pattern: /DevTools listening on (ws:\S+)/ });
    browser.stop = stop;
    browser.base = `chrome-extension://${unpackedId(extension)}/`;
    browser.cdp = await connect(match[1]);
    browser.cdp.on((method, params, session) => browser.event(method, params, session));
    await browser.cdp.send('Target.setDiscoverTargets', { discover: true });
    // The service worker is running once the extension is installed.
    const { targetInfos } = await until(async () => {
      const all = await browser.cdp.send('Target.getTargets');
      return all.targetInfos.some((info) => info.url === `${browser.base}background.js`) && all;
    }, 'the extension to start');
    for (const info of targetInfos) if (browser.watched.includes(info.type)) await browser.session(info.targetId);
    return browser;
  }

  event(method, params, session) {
    // Every watched page and worker is attached as soon as it appears, so that its console is seen.
    if (method === 'Target.targetCreated' && this.watched.includes(params.targetInfo.type)) {
      this.session(params.targetInfo.targetId).catch(() => {});
    } else if (method === 'Target.targetDestroyed') {
      this.sessions.delete(params.targetId);
    } else if (method === 'Runtime.consoleAPICalled') {
      const text = params.args.map((arg) => arg.value ?? arg.description ?? '').join(' ');
      this.messages.push({ kind: 'script', level: params.type, text, url: '' });
    } else if (method === 'Runtime.exceptionThrown') {
      const { exceptionDetails: details } = params;
      const text = details.exception?.description ?? details.text;
      this.messages.push({ kind: 'script', level: 'error', text, url: details.url ?? '' });
    } else if (method === 'Log.entryAdded') {
      const { level, text, url = '' } = params.entry;
      this.messages.push({ kind: 'browser', level, text, url });
    }
  }

  session(target) {
    if (!this.sessions.has(target)) {
      this.sessions.set(target, (async () => {
        const { sessionId } = await this.cdp.send('Target.attachToTarget', { targetId: target, flatten: true });
        await this.cdp.send('Runtime.enable', {}, sessionId);
        await this.cdp.send('Log.enable', {}, sessionId);
        return sessionId;
      })().catch((error) => {
        this.sessions.delete(target);
        throw error;
      }));
    }
    return this.sessions.get(target);
  }

  async worker() {
    const { targetInfos } = await this.cdp.send('Target.getTargets');
    return targetInfos.find((info) => info.url === `${this.base}background.js`)?.targetId;
  }

  async inBackground(fn, ...args) {
    const worker = await this.worker();
    return new ChromiumPage(this.cdp, worker, await this.session(worker)).eval(fn, ...args);
  }

  /** Writes to the console of the background worker. Proves that its messages are collected. */
  logInBackground(text) {
    return this.inBackground((message) => console.log(message), text);
  }

  async findPopup() {
    const tab = (await this.tabs()).find(({ url }) => url === `${this.base}popup.html`);
    return tab && this.attach(tab.id);
  }

  async openPopup() {
    // The worker is listed a moment before it has its APIs.
    await until(() => this.inBackground(() => chrome.action.openPopup().then(() => true)), 'the popup to open');
    return this.popup();
  }

  async closePopup() {
    const popup = await this.findPopup();
    if (!popup) return;
    await popup.close();
    await until(async () => !await this.findPopup(), 'the popup to close');
  }

  badge() {
    return this.inBackground(() => chrome.action.getBadgeText({}));
  }

  async backgroundRuns() {
    return await this.worker() !== undefined;
  }

  async tabs() {
    const { targetInfos } = await this.cdp.send('Target.getTargets');
    return targetInfos.filter((info) => info.type === 'page').map((info) => ({ id: info.targetId, url: info.url }));
  }

  async attach(target) {
    return new ChromiumPage(this.cdp, target, await this.session(target));
  }

  closeTab(target) {
    return this.cdp.send('Target.closeTarget', { targetId: target });
  }

  async blank() {
    const { targetId } = await this.cdp.send('Target.createTarget', { url: 'about:blank' });
    return this.attach(targetId);
  }

  async close() {
    this.cdp.close();
    await this.stop();
  }
}

class Firefox extends Browser {
  engine = 'firefox';

  static async launch({ binary, directory, extension, downloads, hosts, language }) {
    const browser = new Firefox();
    const profile = join(directory, 'profile');
    await mkdir(profile, { recursive: true });
    const id = JSON.parse(readFileSync(join(extension, 'manifest.json'), 'utf8')).browser_specific_settings.gecko.id;
    const uuid = randomUUID();
    const prefs = {
      // A fixed internal ID, so that the pages of the extension have known addresses.
      'extensions.webextensions.uuids': JSON.stringify({ [id]: uuid }),
      'browser.download.folderList': 2,
      'browser.download.dir': downloads,
      'browser.download.useDownloadDir': true,
      'browser.download.always_ask_before_handling_new_types': false,
      'pdfjs.disabled': true,
      // Test profile only: the two made-up names of the fake issuer are this computer.
      'network.dns.localDomains': hosts.join(','),
      'network.trr.mode': 5,
      'network.proxy.type': 0,
      // Prints console calls of pages and of the background script, which never reach the parent process.
      'devtools.console.stdout.content': true,
      // The tests click as soon as something shows. These would swallow such clicks: the delays for newly
      // shown prompts and pages, and the download panel opening over the page.
      'security.notification_enable_delay': 0,
      'dom.input_events.security.minNumTicks': 0,
      'dom.input_events.security.minTimeElapsedInMS': 0,
      'browser.download.alwaysOpenPanel': false,
      'intl.locale.requested': language,
      // No start page: it would be a request to the internet.
      'browser.startup.page': 0,
      'browser.startup.homepage_override.mstone': 'ignore',
      'startup.homepage_welcome_url': 'about:blank',
      'startup.homepage_welcome_url.additional': '',
      'browser.shell.checkDefaultBrowser': false,
      'datareporting.policy.dataSubmissionEnabled': false,
      'app.update.disabledForTesting': true,
      // Nothing from the internet: no add-on updates, experiments, remote settings or download reputation checks.
      'extensions.update.enabled': false,
      'extensions.systemAddon.update.enabled': false,
      'extensions.getAddons.cache.enabled': false,
      'app.normandy.enabled': false,
      'nimbus.rollouts.enabled': false,
      'services.settings.server': 'data:,#remote-settings-dummy/v1',
      'network.captive-portal-service.enabled': false,
      'network.connectivity-service.enabled': false,
      'browser.safebrowsing.malware.enabled': false,
      'browser.safebrowsing.phishing.enabled': false,
      'browser.safebrowsing.downloads.enabled': false,
    };
    await writeFile(join(profile, 'user.js'),
      Object.entries(prefs).map(([key, value]) => `user_pref(${JSON.stringify(key)}, ${JSON.stringify(value)});\n`).join(''));
    // "System access" lets the test use the browser's own window: to open extension pages, which the protocol
    // refuses to navigate to, to answer the permission prompt and to read the consoles.
    const { match, stop } = await start(binary,
      ['--headless', '--no-remote', '--profile', profile, '--remote-debugging-port=0', '--remote-allow-system-access'], {
        env: { HOME: directory, TMPDIR: directory, MOZ_REMOTE_ALLOW_SYSTEM_ACCESS: '1' },
        pattern: /WebDriver BiDi listening on (ws:\S+)/,
        output: (chunk) => {
          for (const line of chunk.split('\n')) {
            const call = /^console\.(\w+): (.*)$/.exec(line);
            if (call) browser.messages.push({ kind: 'script', level: call[1], text: call[2], url: '' });
          }
        },
      });
    browser.stop = stop;
    browser.base = `moz-extension://${uuid}/`;
    browser.bidi = await connect(`${match[1]}/session`);
    // Test profile only: accepts the throwaway certificate of the fake issuer.
    await browser.bidi.send('session.new', { capabilities: { alwaysMatch: { acceptInsecureCerts: true } } });
    const { contexts } = await browser.bidi.send('browsingContext.getTree', { 'moz:scope': 'chrome' });
    browser.window = new FirefoxPage(browser.bidi, contexts[0].context);
    await browser.window.eval(collectFirefoxConsole);
    await browser.window.eval(knowPopup);
    browser.id = id;
    await browser.bidi.send('webExtension.install', { extensionData: { type: 'path', path: extension } });
    return browser;
  }

  async console() {
    // Console calls arrive on stdout, errors and warnings are kept in the browser window.
    return [...this.messages, ...await this.window.eval(() => window.collected)];
  }

  async findPopup() {
    const open = await this.window.eval(() => {
      const popup = document.querySelector('.webextension-popup-browser');
      return popup?.closest('panel').state === 'open' && popup.currentURI.spec.endsWith('/popup.html');
    });
    return open && this.attach('popup');
  }

  async openPopup() {
    await this.window.eval((id) => {
      const { extension } = WebExtensionPolicy.getByID(id);
      return ChromeUtils.importESModule('resource://gre/modules/ExtensionParent.sys.mjs')
        .ExtensionParent.apiManager.global.browserActionFor(extension).openPopup(window, true).then(() => true);
    }, this.id);
    return this.popup();
  }

  async closePopup() {
    await this.window.eval(() => document.querySelector('.webextension-popup-browser')?.closest('panel').hidePopup());
    await until(() => this.window.eval(() => !document.querySelector('.webextension-popup-browser')), 'the popup to close');
  }

  badge() {
    // The button itself is hidden in the extensions menu at first, and draws no badge there.
    return this.window.eval((id) => {
      const { extension } = WebExtensionPolicy.getByID(id);
      return ChromeUtils.importESModule('resource://gre/modules/ExtensionParent.sys.mjs')
        .ExtensionParent.apiManager.global.browserActionFor(extension).action.getContextData(gBrowser.selectedTab).badgeText;
    }, this.id);
  }

  backgroundRuns() {
    return this.window.eval((id) => WebExtensionPolicy.getByID(id).extension.backgroundState === 'running', this.id);
  }

  async logInBackground(text) {
    await (await this.popup()).eval(async (message) => {
      (await browser.runtime.getBackgroundPage()).console.log(message);
    }, text);
  }

  async open(url) {
    if (!url.startsWith(this.base)) return super.open(url);
    const known = new Set((await this.tabs()).map((tab) => tab.id));
    await this.window.eval((address) => window.openTrustedLinkIn(address, 'tab'), url);
    const page = await this.newPage(url, known);
    await page.waitFor(() => document.readyState === 'complete');
    return page;
  }

  /** Clicks a button of the browser's own prompt for more permissions, and waits for the prompt to go. */
  async answerPermissionPrompt(allow) {
    const prompt = () => this.window.eval((button) => {
      const found = document.getElementById('addon-webext-permissions-notification');
      if (!found || found.hidden || !found.getClientRects().length) return false;
      if (button) found[button].click();
      return true;
    }, null);
    await until(prompt, 'the permission prompt');
    await this.window.eval((button) => document.getElementById('addon-webext-permissions-notification')[button].click(),
      allow ? 'button' : 'secondaryButton');
    await until(async () => !(await prompt()), 'the permission prompt to close');
  }

  async tabs() {
    const { contexts } = await this.bidi.send('browsingContext.getTree', { maxDepth: 0 });
    return contexts.map((context) => ({ id: context.context, url: context.url }));
  }

  async attach(context) {
    return new FirefoxPage(this.bidi, context, this.window);
  }

  closeTab(context) {
    return this.bidi.send('browsingContext.close', { context });
  }

  async blank() {
    const { context } = await this.bidi.send('browsingContext.create', { type: 'tab' });
    return this.attach(context);
  }

  async close() {
    await this.bidi.send('session.end').catch(() => {});
    this.bidi.close();
    await this.stop();
  }
}

/** Runs in the browser window of Firefox: the next file dialog returns `path` without being shown. */
const mockFilePicker = `(path) => {
  window.filePicked = false;
  const registrar = Components.manager.QueryInterface(Ci.nsIComponentRegistrar);
  const contract = '@mozilla.org/filepicker;1';
  const id = Components.ID(Services.uuid.generateUUID().toString());
  const file = Cc['@mozilla.org/file/local;1'].createInstance(Ci.nsIFile);
  file.initWithPath(path);
  const picker = {
    QueryInterface: ChromeUtils.generateQI(['nsIFilePicker']),
    init() {}, appendFilter() {}, appendFilters() {}, appendRawFilter() {},
    file,
    open(callback) {
      Services.tm.dispatchToMainThread(() => {
        window.filePicked = true;
        callback.done(Ci.nsIFilePicker.returnOK);
      });
    },
  };
  registrar.registerFactory(id, 'test file picker', contract, { createInstance: (iid) => picker.QueryInterface(iid) });
}`;

/** Runs in the browser window of Firefox: the protocol only knows tabs, so this adds the popup as "popup". */
const knowPopup = `() => {
  const { NavigableManager } = ChromeUtils.importESModule('chrome://remote/content/shared/NavigableManager.sys.mjs');
  const original = NavigableManager.getBrowsingContextById.bind(NavigableManager);
  NavigableManager.getBrowsingContextById = (id) => (id === 'popup'
    ? document.querySelector('.webextension-popup-browser')?.browsingContext ?? null : original(id));
}`;

/** Runs in the browser window of Firefox: keeps the errors and warnings of all processes. */
const collectFirefoxConsole = `() => {
  window.collected = [];
  Services.console.registerListener({ observe(message) {
    if (!(message instanceof Ci.nsIScriptError)) return;
    const level = message.flags & Ci.nsIScriptError.warningFlag ? 'warning' : message.flags & 8 ? 'info' : 'error';
    collected.push({ kind: /javascript/i.test(message.category) ? 'script' : 'browser', level,
      text: message.errorMessage, url: message.sourceName, category: message.category });
  } });
}`;

/**
 * Starts a headless browser with the unpacked extension in `extension`, in a temporary profile that
 * `close()` deletes. `hosts` are names that resolve to this computer. Chromium's background worker may never stop
 * once a debugger has been attached to it, so that can be left out with `watchBackground`.
 */
export async function launch(engine, { extension, hosts = [], language = 'en-US', watchBackground = true }) {
  const directory = await mkdtemp(join(tmpdir(), `passcatcher-${engine}-`));
  const remove = () => rm(directory, { recursive: true, force: true, maxRetries: 5, retryDelay: 100 });
  const downloads = join(directory, 'downloads');
  await mkdir(downloads);
  let browser;
  try {
    const Engine = engine === 'chromium' ? Chromium : Firefox;
    browser = await Engine.launch({ binary: findBrowser(engine), directory, extension, downloads, hosts, language, watchBackground });
  } catch (error) {
    await remove();
    throw error;
  }
  browser.downloads = downloads;
  const close = browser.close.bind(browser);
  browser.close = async () => {
    await close();
    await remove();
  };
  return browser;
}
