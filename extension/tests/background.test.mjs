import assert from 'node:assert/strict';
import { afterEach, beforeEach, test } from 'node:test';

const stored = {};
const menus = [];
const downloads = new Map();
const events = {};
const event = (name) => ({ addListener: (listener) => { events[name] = listener; } });
const badge = { text: '' };
let popups = 0;
let popupBroken = false;

globalThis.chrome = {
  runtime: {
    id: 'self',
    onConnect: event('connect'),
    getPlatformInfo: async () => ({}),
    getManifest: () => ({ host_permissions: ['file:///*'] }),
  },
  storage: {
    session: {
      get: async (key) => (key in stored ? { [key]: structuredClone(stored[key]) } : {}),
      remove: async (key) => { delete stored[key]; },
      set: async (values) => { Object.assign(stored, structuredClone(values)); },
    },
  },
  extension: { isAllowedFileSchemeAccess: async () => false },
  permissions: { contains: async () => false, onAdded: event('granted') },
  contextMenus: {
    update: async () => { throw new Error('no such entry'); },
    create: (menu) => menus.push(menu),
    onClicked: event('menu'),
  },
  action: {
    openPopup: () => {
      popups += 1;
      if (popupBroken) throw new Error('not allowed');
      return Promise.reject(new Error('no window'));
    },
    setBadgeText: ({ text }) => { badge.text = text; },
    setBadgeTextColor() {},
    setBadgeBackgroundColor() {},
  },
  downloads: {
    onCreated: event('created'),
    onChanged: event('changed'),
    search: async ({ id }) => (downloads.has(id) ? [downloads.get(id)] : []),
  },
  i18n: { getMessage: (key) => key },
};
// Just enough of a database to list the phones, of which there are none at first.
const phones = [];
const later = (request, name) => queueMicrotask(() => request[name]());
globalThis.indexedDB = {
  open: () => {
    const request = {
      result: {
        close() {},
        transaction: () => {
          const transaction = { objectStore: () => ({ get: () => ({}), getAll: () => ({ result: structuredClone(phones) }) }) };
          setTimeout(() => transaction.oncomplete());
          return transaction;
        },
      },
    };
    later(request, 'onsuccess');
    return request;
  },
};
stored.keeping = true; // As if the browser had stopped the script while it kept a pass.

await import('../background.js');

const settle = () => new Promise((resolve) => setTimeout(resolve, 10));
const item = (id, more = {}) => ({
  id, url: 'https://example.com/get', filename: '', mime: '', state: 'in_progress', startTime: new Date().toISOString(), ...more,
});

/** A window that is connected to the background. */
function connect(name = 'popup') {
  const port = {
    name,
    postMessage: (state) => { port.state = structuredClone(state); },
    onMessage: { addListener: (listener) => { port.tell = listener; } },
    onDisconnect: { addListener: (listener) => { port.close = listener; } },
  };
  events.connect(port);
  return port;
}

/** What is waiting to be sent. Afterwards there is nothing. */
async function received() {
  const port = connect();
  const { items } = port.state;
  for (const { id } of items) port.tell({ do: 'remove', id });
  await settle();
  port.close();
  return items.map(({ kind, host, filename, downloaded, state }) => ({ kind, host, filename, downloaded, state }));
}

await settle();
const unseen = { badge: badge.text, keeping: stored.keeping };
const firstPort = connect();
firstPort.close();
const keptMarker = 'keeping' in stored;

test('says so once if the browser has stopped the script while a pass was waiting', () => {
  assert.deepEqual(unseen, { badge: '!', keeping: true }, 'until the user has seen it, even if the script stops again');
  assert.equal(firstPort.state.notice, 'lost');
  assert.equal(keptMarker, false);
  const port = connect();
  assert.equal(port.state.notice, null);
  port.close();
});

afterEach(received); // Also stops the timers.

beforeEach(async () => {
  await settle();
  for (const key of Object.keys(stored)) delete stored[key];
  await received();
  phones.length = 0;
  const port = connect();
  port.tell({ do: 'rename', phoneId: 'none', name: 'x' }); // Reads the phones again.
  await settle();
  assert.deepEqual([port.state.phones, port.state.storageFailed], [[], false]);
  port.close();
  popups = 0;
  downloads.clear();
});

test('a pass download opens the popup once, however often it is reported', async () => {
  const download = item(1, { mime: 'application/vnd.apple.pkpass', filename: '/home/u/Downloads/a.pkpass' });
  downloads.set(1, download);
  await events.created(download);
  await events.created(download);
  await events.changed({ id: 1, filename: { current: download.filename } });
  await events.changed({ id: 1, state: { current: 'complete' } });
  assert.equal(popups, 1);
  assert.equal(badge.text, '1');
  // Nothing about the pass is stored.
  assert.deepEqual(stored, { downloads: [[1, 'done']], keeping: true });
  assert.deepEqual(await received(), [{ kind: 'file', host: 'example.com', filename: 'a.pkpass', downloaded: true, state: 'idle' }]);
  assert.equal(badge.text, '');
  await settle();
  assert.deepEqual(stored, { downloads: [[1, 'done']] });
});

test('a recognised type waits for the filename, so the popup can show it', async () => {
  const download = item(9, { mime: 'application/vnd.apple.pkpass' });
  await events.created(download);
  assert.equal(popups, 0);
  downloads.set(9, { ...download, filename: '/tmp/d.pkpass' });
  await events.changed({ id: 9, filename: { current: '/tmp/d.pkpass' } });
  assert.deepEqual((await received()).map((pass) => pass.filename), ['d.pkpass']);
});

test('a filename that arrives later still counts', async () => {
  await events.created(item(2));
  assert.equal(popups, 0);
  downloads.set(2, item(2, { filename: '/tmp/b.pkpass' }));
  await events.changed({ id: 2, filename: { current: '/tmp/b.pkpass' } });
  await events.changed({ id: 2, state: { current: 'complete' } });
  assert.equal((await received()).length, 1);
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
  assert.equal(popups, 0);
});

test('remembered downloads are limited', async () => {
  for (let id = 1000; id < 1150; id += 1) await events.created(item(id));
  assert.equal(stored.downloads.length, 100);
});

test('context menu', async () => {
  assert.deepEqual(menus.map((menu) => [menu.title, menu.contexts]), [['menuSendLink', ['link']]]);
  popupBroken = true;
  events.menu({ menuItemId: 'send-link', linkUrl: 'https://example.com/offer' });
  popupBroken = false;
  assert.equal(popups, 1, 'at once, while the click is still being handled');
  events.menu({ menuItemId: 'send-link', linkUrl: 'javascript:void 0' });
  assert.deepEqual(await received(), [{ kind: 'text', host: 'example.com', filename: null, downloaded: false, state: 'idle' }]);
});

test('an open popup shows new passes itself, a tab for choosing files does not count', async () => {
  const tab = connect('tab');
  events.menu({ menuItemId: 'send-link', linkUrl: 'https://example.com/1' });
  assert.equal(popups, 1);
  const popup = connect();
  events.menu({ menuItemId: 'send-link', linkUrl: 'https://example.com/2' });
  assert.equal(popups, 1);
  assert.equal(popup.state.items.length, 2);
  tab.close();
  popup.close();
  assert.equal(badge.text, '2');
});

test('the popup comes back once access is allowed, if the question had closed it', async () => {
  await events.granted(); // From the settings, with nothing to send.
  assert.equal(popups, 0);
  const popup = connect();
  phones.push({ id: 'p', name: 'Phone', address: '192.168.1.2:47837', createdAt: 0 });
  await popup.tell({ do: 'rename', phoneId: 'p', name: 'Phone' });
  await settle();
  popup.tell({ do: 'link', text: 'https://example.com/a.pkpass' });
  await settle();
  assert.equal(popup.state.items[0].state, 'asking');
  await events.granted();
  assert.equal(popups, 0, 'still open');
  popup.close();
  await events.granted();
  assert.equal(popups, 1);
});

test('a window that is closing does not stop anything', async () => {
  const closing = connect();
  closing.postMessage = () => { throw new Error('disconnected'); };
  const other = connect('tab');
  events.menu({ menuItemId: 'send-link', linkUrl: 'https://example.com/1' });
  assert.equal(other.state.items.length, 1);
  assert.equal(badge.text, '1');
  assert.equal(popups, 1);
  other.close();
  closing.close();
});

test('commands wait for a change of the phones, and links only go to the phone on screen', async () => {
  phones.push({ id: 'p', name: 'Phone', address: '192.168.1.2:47837', createdAt: 0 });
  const popup = connect();
  popup.tell({ do: 'rename', phoneId: 'p', name: 'Phone' }); // Reads the phones, which takes a moment.
  popup.tell({ do: 'link', text: 'https://example.com/a.pkpass', phoneId: 'p' });
  popup.tell({ do: 'link', text: 'https://example.com/b.pkpass', phoneId: 'removed meanwhile' });
  const seen = [];
  const { postMessage } = popup;
  popup.postMessage = (state) => { postMessage(state); if (state.select) seen.push(state.select); };
  await settle();
  assert.deepEqual(popup.state.items.map((entry) => entry.state), ['asking', 'idle']);
  assert.deepEqual(seen, popup.state.items.map((entry) => entry.id), 'the window learns what it has added');
  popup.tell({ do: 'denied', origin: 'https://example.com/*' });
  await settle();
  assert.deepEqual(popup.state.items.map((entry) => entry.reason), ['denied', '']);
  popup.close();
});

test('a database that fails is tried again with the next window', async () => {
  const { open } = indexedDB;
  indexedDB.open = () => { throw new Error('broken'); };
  const popup = connect();
  popup.tell({ do: 'rename', phoneId: 'p', name: 'x' });
  await settle();
  assert.equal(popup.state.storageFailed, true);
  popup.close(); // The phones are still known, so sending works.
  const next = connect();
  assert.equal(next.state.storageFailed, false);
  indexedDB.open = open;
  next.close();
});

test('unknown commands and files that are no pass are ignored', async () => {
  const port = connect('tab');
  port.tell({ do: 'constructor' });
  port.tell({ do: 'nonsense' });
  port.tell({ do: 'file', id: null, filename: 'a.pkpass', data: btoa('hello') });
  await settle();
  assert.equal(port.state.items.length, 0);
  port.tell({ do: 'file', id: null, filename: 'a.pkpass', data: btoa('PK\x03\x04') });
  await settle();
  assert.deepEqual(port.state.items.map((entry) => [entry.filename, entry.ready]), [['a.pkpass', true]]);
  port.close();
});
