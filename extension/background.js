// Context menu, toolbar button and download watcher. Nothing about a pass is logged or written to disk:
// storage.session lives in memory and is gone when the browser closes.

import { api } from './lib/api.js';
import { isPassDownload } from './lib/detect.js';
import { downloadHandoff, linkHandoff } from './lib/handoff.js';
import { t } from './lib/i18n.js';

const MENU_ID = 'send-link';
// A download older than this when first reported is history being replayed, not something that just happened.
const FRESH_MILLIS = 60_000;
const MAX_REMEMBERED = 100;
const HANDOFF_MILLIS = 60_000;

async function openSendPage(handoff) {
  const key = Array.from(crypto.getRandomValues(new Uint8Array(16)), (b) => b.toString(16).padStart(2, '0')).join('');
  // Pages that were closed before they could read their handoff leave it behind.
  const stale = Object.entries(await api.storage.session.get(null))
    .filter(([name, value]) => name.startsWith('handoff:') && !(Date.now() - value.at < HANDOFF_MILLIS));
  await api.storage.session.remove(stale.map(([name]) => name));
  await api.storage.session.set({ [`handoff:${key}`]: { ...handoff, at: Date.now() } });
  try {
    await api.tabs.create({ url: api.runtime.getURL(`send.html#${key}`) });
  } catch (error) {
    await api.storage.session.remove(`handoff:${key}`);
    throw error;
  }
}

async function createMenu() {
  await api.contextMenus.removeAll();
  api.contextMenus.create({
    id: MENU_ID,
    title: t('menuSendLink'),
    contexts: ['link'],
    targetUrlPatterns: ['http://*/*', 'https://*/*'],
  });
}

// Download events arrive in quick succession. Handling them one after another means a download opens one page.
let queue = Promise.resolve();
function inOrder(task) {
  queue = queue.then(task).catch(() => {});
  return queue;
}

/**
 * `seen` maps a download id to `watching` (new, no page opened yet) or `done`. It is kept in
 * storage.session so that it survives a restart of the background script.
 */
async function loadSeen() {
  return new Map((await api.storage.session.get('downloads')).downloads ?? []);
}

async function saveSeen(seen) {
  await api.storage.session.set({ downloads: [...seen].slice(-MAX_REMEMBERED) });
}

const isForeign = (item) => item.byExtensionId !== api.runtime.id && item.state !== 'interrupted';

// Chromium names the file a moment after the download starts, or once the user has answered "Save as".
// Waiting for the name lets the page show it and keeps the page from covering that dialog.
async function consider(item, seen) {
  if (isPassDownload(item) && (item.filename || item.state === 'complete')) {
    seen.set(item.id, 'done');
    await saveSeen(seen);
    await openSendPage(downloadHandoff(item));
  } else {
    seen.set(item.id, 'watching');
    await saveSeen(seen);
  }
}

api.downloads.onCreated.addListener((item) => inOrder(async () => {
  if (!isForeign(item) || !(Date.now() - Date.parse(item.startTime) < FRESH_MILLIS)) return;
  const seen = await loadSeen();
  if (seen.get(item.id) !== 'done') await consider(item, seen);
}));

// The filename and sometimes the type are only known later.
api.downloads.onChanged.addListener((delta) => {
  if (!delta.filename && !delta.mime && !delta.finalUrl && !delta.state) return undefined;
  return inOrder(async () => {
    const seen = await loadSeen();
    if (seen.get(delta.id) !== 'watching') return;
    const [item] = await api.downloads.search({ id: delta.id });
    if (item && isForeign(item)) await consider(item, seen);
  });
});

api.contextMenus.onClicked.addListener((info) => {
  const handoff = info.menuItemId === MENU_ID ? linkHandoff(info.linkUrl) : null;
  if (handoff) openSendPage(handoff).catch(() => {});
});

api.action.onClicked.addListener(() => {
  api.tabs.create({ url: api.runtime.getURL('send.html') }).catch(() => {});
});

api.runtime.onInstalled.addListener(() => inOrder(createMenu));
api.runtime.onStartup.addListener(() => inOrder(createMenu));
