import assert from 'node:assert/strict';
import { beforeEach, test } from 'node:test';

const session = {};
const local = {};
const menus = [];
const downloads = new Map();
const events = {};
const event = (name) => ({ addListener: (listener) => { events[name] = listener; } });
/** The viewer: null, or what it has been told. */
let viewer = null;
let calls = [];
let loadable = true;
const area = (data) => ({
  get: async (key) => (key in data ? { [key]: structuredClone(data[key]) } : {}),
  set: async (values) => { Object.assign(data, structuredClone(values)); },
  remove: async (key) => { delete data[key]; },
});

globalThis.chrome = {
  runtime: {
    id: 'self',
    getURL: (path) => `ext/${path}`,
    onMessage: event('message'),
    onInstalled: event('installed'),
    sendMessage: async (message) => {
      if (!viewer) throw new Error('Receiving end does not exist.');
      viewer.push(message);
      return { tabId: 5 };
    },
  },
  storage: { session: area(session), local: area(local) },
  extension: { isAllowedFileSchemeAccess: async () => true },
  contextMenus: {
    update: async () => { throw new Error('no such entry'); },
    create: (menu) => menus.push(menu),
    onClicked: event('menu'),
  },
  action: { onClicked: event('action') },
  tabs: {
    onRemoved: event('removed'),
    create: async ({ url }) => { calls.push(`create ${url}`); },
    update: async (id, change) => {
      if (change.url && !loadable) throw new Error('no such tab');
      calls.push(`update ${id} ${change.url ?? 'active'}`);
      return { windowId: 1 };
    },
  },
  windows: { update: async (id) => { calls.push(`focus ${id}`); } },
  downloads: {
    onCreated: event('created'),
    onChanged: event('changed'),
    search: async ({ id }) => (downloads.has(id) ? [downloads.get(id)] : []),
    download: async ({ filename }) => { calls.push(`save ${filename}`); },
  },
  webRequest: {
    onHeadersReceived: { addListener: (listener, filter, extra) => { events.headers = listener; events.filter = [filter, extra]; } },
    filterResponseData: () => (globalThis.filter = { close() {} }),
  },
  i18n: { getMessage: (key) => key },
};
local.switching = true; // As if Chromium had restarted the extension because the user allowed access to files.
await import('../background.js');

const settle = () => new Promise((resolve) => setTimeout(resolve, 10));
const PASS = 'application/vnd.apple.pkpass';
const item = (id, more = {}) => ({
  id, url: 'https://example.com/get', filename: '', mime: '', state: 'in_progress', startTime: new Date().toISOString(), ...more,
});
/** What a viewer gets when it has loaded. */
function ready() {
  let reply;
  events.message({ do: 'ready', since: 1 }, { tab: { id: 5 } }, (value) => { reply = value; });
  return reply.pass;
}
await settle();
const afterSwitch = { calls, local: { ...local } };

beforeEach(() => {
  ready(); // No viewer is loading.
  viewer = null;
  loadable = true;
  calls = [];
  downloads.clear();
  for (const key of Object.keys(session)) delete session[key];
});

test('comes back after the user has allowed access to files', () => {
  assert.deepEqual(afterSwitch, { calls: ['create ext/viewer.html'], local: {} });
});

test('a pass download opens the viewer once, however often it is reported', async () => {
  const download = item(1, { mime: PASS, filename: '/home/u/Downloads/a.pkpass' });
  downloads.set(1, download);
  await events.created(download);
  await events.created(download);
  await events.changed({ id: 1, filename: { current: download.filename } });
  await events.changed({ id: 1, state: { current: 'complete' } });
  assert.deepEqual(calls, ['create ext/viewer.html']);
  const { id, ...pass } = ready();
  assert.deepEqual(pass, { kind: 'file', url: 'https://example.com/get', filename: 'a.pkpass', download: 1 });
  assert.deepEqual(session, { downloads: [[1, 'done']] }, 'nothing about the pass is stored');
});

test('there is one viewer, and it shows the newest pass', async () => {
  await events.created(item(11, { filename: '/tmp/a.pkpass' }));
  await events.created(item(12, { filename: '/tmp/b.pkpass' })); // The viewer is still loading.
  assert.deepEqual(calls, ['create ext/viewer.html']);
  assert.equal(ready().filename, 'b.pkpass');
  viewer = [];
  calls = [];
  await events.created(item(13, { filename: '/tmp/c.pkpass' }));
  assert.deepEqual(viewer.map((message) => [message.do, message.pass.filename]), [['show', 'c.pkpass']]);
  assert.deepEqual(calls, ['update 5 active', 'focus 1']);
  await events.action();
  assert.equal(viewer[1].do, 'focus');
});

test('a pass is forgotten when its tab is closed, and kept when the page reloads', async () => {
  await events.created(item(21, { filename: '/tmp/a.pkpass' }));
  assert.equal(ready().filename, 'a.pkpass');
  events.removed(4);
  assert.equal(ready().filename, 'a.pkpass');
  events.removed(5);
  assert.equal(ready(), null);
});

test('a filename that arrives later still counts', async () => {
  await events.created(item(2));
  await events.created(item(9, { mime: PASS })); // The type alone waits for the name, to show it.
  assert.deepEqual(calls, []);
  downloads.set(9, item(9, { mime: PASS, filename: '/tmp/d.pkpass' }));
  await events.changed({ id: 9, filename: { current: '/tmp/d.pkpass' } });
  assert.equal(ready().filename, 'd.pkpass');
  downloads.set(2, item(2, { filename: '/tmp/b.pkpass' }));
  await events.changed({ id: 2, filename: { current: '/tmp/b.pkpass' } });
  assert.equal(ready().filename, 'b.pkpass');
});

test('old, interrupted, own, unrelated and unseen downloads are ignored', async () => {
  const pass = { filename: '/tmp/c.pkpass' };
  await events.created(item(3, { ...pass, startTime: new Date(Date.now() - 3_600_000).toISOString() }));
  await events.created(item(4, { ...pass, state: 'interrupted' }));
  await events.created(item(5, { ...pass, byExtensionId: 'self' }));
  await events.created(item(6, { filename: '/tmp/c.zip', mime: 'application/zip' }));
  downloads.set(7, item(7, pass));
  await events.changed({ id: 7, filename: { current: pass.filename } });
  await events.created(item(8));
  downloads.set(8, item(8, { ...pass, state: 'interrupted' }));
  await events.changed({ id: 8, state: { current: 'interrupted' } });
  assert.deepEqual(calls, []);
});

test('remembered downloads are limited', async () => {
  for (let id = 1000; id < 1150; id += 1) await events.created(item(id));
  assert.equal(session.downloads.length, 100);
});

test('context menu', async () => {
  assert.deepEqual(menus.map((menu) => [menu.title, menu.contexts]), [['menuSendLink', ['link']]]);
  events.menu({ menuItemId: 'send-link', linkUrl: 'javascript:void 0' });
  await settle();
  assert.deepEqual(calls, []);
  events.menu({ menuItemId: 'send-link', linkUrl: 'https://example.com/offer' });
  await settle();
  assert.deepEqual(calls, ['create ext/viewer.html']);
  assert.equal(ready().text, 'https://example.com/offer');
});

const answer = (more = {}, headers = { 'Content-Type': PASS, 'Content-Disposition': 'attachment; filename="x.pkpass"' }) => ({
  requestId: '1', statusCode: 200, tabId: 3, type: 'main_frame', url: 'https://example.com/get',
  responseHeaders: Object.entries({ Server: 'x', ...headers }).map(([name, value]) => ({ name, value })), ...more,
});
async function deliver(...chunks) {
  for (const chunk of chunks) globalThis.filter.ondata({ data: new Uint8Array(chunk).buffer });
  globalThis.filter.onstop();
  await settle();
}

test('Firefox: a pass opens in its own tab and is saved as well', async () => {
  const { responseHeaders } = events.headers(answer());
  assert.deepEqual(responseHeaders, [{ name: 'Server', value: 'x' }, { name: 'Content-Type', value: 'text/html' }]);
  await deliver([0x50, 0x4b], [3, 4]);
  assert.deepEqual(calls.sort(), ['save x.pkpass', 'update 3 ext/viewer.html']);
  const pass = ready();
  assert.deepEqual([pass.filename, [...pass.bytes], pass.download], ['x.pkpass', [0x50, 0x4b, 3, 4], undefined]);
});

test('Firefox: a page with a frame stays, and so does the pass if its tab is gone', async () => {
  events.headers(answer({ type: 'sub_frame' }));
  await deliver([1]);
  assert.ok(calls.includes('create ext/viewer.html') && !calls.some((call) => call.startsWith('update')), String(calls));
  ready();
  calls = [];
  loadable = false;
  events.headers(answer());
  await deliver([1]);
  assert.ok(calls.includes('create ext/viewer.html'));
});

test('Firefox: pages, large files and requests without a tab are left alone', () => {
  assert.deepEqual(events.filter, [{ urls: ['http://*/*', 'https://*/*'], types: ['main_frame', 'sub_frame'] }, ['blocking', 'responseHeaders']]);
  assert.equal(events.headers(answer({ url: 'https://example.com/a.pkpass' }, { 'Content-Type': 'text/html' })), undefined);
  assert.equal(events.headers(answer({}, { 'Content-Type': PASS, 'Content-Length': String(16 * 1024 * 1024 + 1) })), undefined);
  assert.equal(events.headers(answer({ tabId: -1 })), undefined);
});
