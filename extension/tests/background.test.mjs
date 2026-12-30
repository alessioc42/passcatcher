import assert from 'node:assert/strict';
import { beforeEach, test } from 'node:test';

const stored = {};
const tabs = [];
const menus = [];
const downloads = new Map();
const events = {};
const event = (name) => ({ addListener: (listener) => { events[name] = listener; } });

globalThis.chrome = {
  runtime: {
    id: 'self',
    getURL: (path) => `chrome-extension://self/${path}`,
    onInstalled: event('installed'),
    onStartup: event('startup'),
  },
  storage: {
    session: {
      get: async (key) => (key === null ? structuredClone(stored)
        : key in stored ? { [key]: structuredClone(stored[key]) } : {}),
      remove: async (keys) => { for (const key of [keys].flat()) delete stored[key]; },
      set: async (values) => { Object.assign(stored, structuredClone(values)); },
    },
  },
  tabs: {
    create: async ({ url }) => {
      if (tabs.broken) throw new Error('no window');
      tabs.push(url);
    },
  },
  contextMenus: {
    removeAll: async () => { menus.length = 0; },
    create: (menu) => menus.push(menu),
    onClicked: event('menu'),
  },
  action: { onClicked: event('action') },
  downloads: {
    onCreated: event('created'),
    onChanged: event('changed'),
    search: async ({ id }) => (downloads.has(id) ? [downloads.get(id)] : []),
  },
  i18n: { getMessage: (key) => key },
};

await import('../background.js');

const settle = () => new Promise((resolve) => setTimeout(resolve, 10));
const item = (id, more = {}) => ({
  id, url: 'https://example.com/get', filename: '', mime: '', state: 'in_progress', startTime: new Date().toISOString(), ...more,
});
const opened = () => tabs.map((url) => {
  const [page, key] = url.split('#');
  assert.equal(page, 'chrome-extension://self/send.html');
  assert.match(key, /^[0-9a-f]{32}$/);
  const { at, ...handoff } = stored[`handoff:${key}`];
  assert.ok(Date.now() - at < 5000);
  return handoff;
});

beforeEach(async () => {
  await settle();
  for (const key of Object.keys(stored)) delete stored[key];
  tabs.length = 0;
  downloads.clear();
});

test('a pass download opens one send page, however often it is reported', async () => {
  const download = item(1, { mime: 'application/vnd.apple.pkpass', filename: '/home/u/Downloads/a.pkpass' });
  downloads.set(1, download);
  await events.created(download);
  await events.created(download);
  await events.changed({ id: 1, filename: { current: download.filename } });
  await events.changed({ id: 1, state: { current: 'complete' } });
  assert.deepEqual(opened(), [{ kind: 'file', url: 'https://example.com/get', filename: 'a.pkpass', downloaded: true }]);
  // Nothing about the pass is kept besides the handoff.
  assert.deepEqual(stored.downloads, [[1, 'done']]);
});

test('a recognised type waits for the filename, so the page can show it', async () => {
  const download = item(9, { mime: 'application/vnd.apple.pkpass' });
  await events.created(download);
  assert.equal(tabs.length, 0);
  downloads.set(9, { ...download, filename: '/tmp/d.pkpass' });
  await events.changed({ id: 9, filename: { current: '/tmp/d.pkpass' } });
  assert.deepEqual(opened().map((handoff) => handoff.filename), ['d.pkpass']);
});

test('a filename that arrives later still counts', async () => {
  await events.created(item(2));
  assert.equal(tabs.length, 0);
  downloads.set(2, item(2, { filename: '/tmp/b.pkpass' }));
  await events.changed({ id: 2, filename: { current: '/tmp/b.pkpass' } });
  await events.changed({ id: 2, state: { current: 'complete' } });
  assert.equal(opened().length, 1);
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
  assert.equal(tabs.length, 0);
});

test('remembered downloads are limited', async () => {
  for (let id = 1000; id < 1150; id += 1) await events.created(item(id));
  assert.equal(stored.downloads.length, 100);
});

test('context menu and toolbar', async () => {
  await events.installed();
  assert.deepEqual(menus.map((menu) => [menu.title, menu.contexts]), [['menuSendLink', ['link']]]);
  events.menu({ menuItemId: 'send-link', linkUrl: 'https://example.com/offer' });
  events.menu({ menuItemId: 'send-link', linkUrl: 'javascript:void 0' });
  await settle();
  assert.deepEqual(opened(), [{ kind: 'text', text: 'https://example.com/offer' }]);
  tabs.length = 0;
  events.action();
  assert.deepEqual(tabs, ['chrome-extension://self/send.html']);
});

test('links do not stay behind when a page never reads them', async () => {
  stored['handoff:old'] = { kind: 'text', text: 'https://example.com/secret', at: Date.now() - 120_000 };
  stored['handoff:new'] = { kind: 'text', text: 'https://example.com/other', at: Date.now() };
  tabs.broken = true;
  events.menu({ menuItemId: 'send-link', linkUrl: 'https://example.com/x' });
  await settle();
  tabs.broken = false;
  assert.deepEqual(Object.keys(stored), ['handoff:new']);
});
