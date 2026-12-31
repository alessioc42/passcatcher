// Notices passes and opens them in viewer.html, which does everything else. There is one viewer and one pass: a new
// pass takes the place of the one before. Nothing about a pass is logged or stored. storage.session lives in memory
// and only holds the numbers of downloads that have been looked at.

import { api } from './lib/api.js';
import { filenameFrom, isPassDownload, isPassResponse } from './lib/detect.js';
import { downloadHandoff, linkHandoff } from './lib/handoff.js';
import { t } from './lib/i18n.js';
import { MAX_ARCHIVE_BYTES } from './lib/protocol.js';

const MENU_ID = 'send-link';
const VIEWER = 'viewer.html';
// A download older than this when first reported is history being replayed, not something that just happened.
const FRESH_MILLIS = 60_000;
const MAX_REMEMBERED = 100;
/** How long a viewer may take to load before another one is opened. */
const LOADING_MILLIS = 5000;

// ---- The viewer ----

/** The pass that the viewer shows, or will show once it has loaded. Kept so that reloading the page works. */
let current = null;
let nextId = Date.now(); // Ids of an earlier run of this script must not come back.
let loadingSince = 0;
let viewerTab;

/** Shows the viewer, in its tab if it is open. `tabId` is a tab that turns into the viewer. */
async function showViewer(message, tabId) {
  const url = api.runtime.getURL(VIEWER);
  if (tabId !== undefined) {
    loadingSince = Date.now();
    // In place of the pass, so that Back leads to the page with the link. An older viewer closes itself.
    if (await api.tabs.update(tabId, { url, loadReplace: true }).then(() => true, () => false)) return;
  } else {
    const viewer = await api.runtime.sendMessage(message).catch(() => null); // Fails if nobody listens.
    if (viewer) {
      const tab = await api.tabs.update(viewer.tabId, { active: true });
      await api.windows.update(tab.windowId, { focused: true });
      return;
    }
    if (Date.now() - loadingSince < LOADING_MILLIS) return; // It will ask for the pass.
  }
  loadingSince = Date.now();
  await api.tabs.create({ url });
}

function openPass(handoff, tabId) {
  current = { ...handoff, id: (nextId += 1) };
  return showViewer({ do: 'show', pass: current }, tabId);
}

api.runtime.onMessage.addListener((message, sender, answer) => {
  if (message.do !== 'ready') return;
  loadingSince = 0;
  viewerTab = sender.tab.id;
  answer({ pass: current });
});

// Whoever closes the tab is done with the pass.
api.tabs.onRemoved.addListener((tabId) => {
  if (tabId === viewerTab && !loadingSince) current = null;
});

api.action.onClicked.addListener(() => showViewer({ do: 'focus' }));

api.runtime.onInstalled.addListener(({ reason }) => {
  if (reason === 'install') showViewer({ do: 'focus' });
});

// Chromium restarts the extension when its access to files is switched, which closes the viewer.
api.storage.local.get('switching').then(async ({ switching }) => {
  if (!switching || !await api.extension.isAllowedFileSchemeAccess()) return;
  await api.storage.local.remove('switching');
  await showViewer({ do: 'focus' });
});

// ---- Firefox: reaching the phone ----

// Firefox does not let a tab that came from a website on the internet reach the local network, not even once it shows
// the viewer. This page never was anywhere else, so the viewer calls its fetch().
const KEEP_ALIVE_MILLIS = 10_000;
globalThis.fetchFromBackground = async (url, options) => {
  // Firefox stops an idle background after 30 seconds. Calling an extension API restarts that clock.
  const alive = setInterval(() => api.runtime.getPlatformInfo(), KEEP_ALIVE_MILLIS);
  try {
    const response = await fetch(url, options);
    return new Response(await response.arrayBuffer(), { status: response.status });
  } finally {
    clearInterval(alive);
  }
};

// ---- Firefox: opening passes instead of downloading them ----

const header = (details, name) => details.responseHeaders.find((entry) => entry.name.toLowerCase() === name)?.value ?? '';

/**
 * Like a PDF, a pass opens in the tab in which it was clicked. This is the answer the browser already got, so it
 * works for links that work once and for forms. Firefox only calls this for sites that the user has allowed.
 */
function takeResponse(details) {
  const disposition = header(details, 'content-disposition');
  const response = { status: details.statusCode, type: header(details, 'content-type'), disposition, url: details.url };
  if (details.tabId < 0 || !isPassResponse(response)) return undefined;
  // Too large to send. It stays an ordinary download.
  if (Number(header(details, 'content-length')) > MAX_ARCHIVE_BYTES) return undefined;

  const filter = api.webRequest.filterResponseData(details.requestId);
  const chunks = [];
  filter.ondata = ({ data }) => chunks.push(data);
  filter.onstop = async () => {
    filter.close();
    const file = new Blob(chunks, { type: 'application/octet-stream' });
    const filename = filenameFrom(disposition, details.url);
    saveFile(file, filename);
    const bytes = new Uint8Array(await file.arrayBuffer());
    // A frame is part of a page that must stay.
    openPass({ kind: 'file', url: details.url, filename, bytes }, details.type === 'main_frame' ? details.tabId : undefined);
  };
  // The body only gets here if the browser would show it. Nobody sees the empty page.
  const kept = details.responseHeaders.filter(({ name }) => !['content-type', 'content-disposition'].includes(name.toLowerCase()));
  return { responseHeaders: [...kept, { name: 'Content-Type', value: 'text/html' }] };
}

/** The download that the user asked for. */
async function saveFile(file, filename) {
  const url = URL.createObjectURL(file);
  const save = (name) => api.downloads.download({ url, filename: name, saveAs: false });
  await save(filename ?? 'pass.pkpass').catch(() => save('pass.pkpass')).catch(() => {});
  setTimeout(() => URL.revokeObjectURL(url), 20_000);
}

if (api.webRequest?.filterResponseData) {
  api.webRequest.onHeadersReceived.addListener(takeResponse,
    { urls: ['http://*/*', 'https://*/*'], types: ['main_frame', 'sub_frame'] }, ['blocking', 'responseHeaders']);
}

// ---- Downloads and links ----

/**
 * Browsers remember the entry, but Firefox forgets it when the extension is switched off and on. So this looks at
 * every start, and creates it only if it is missing: creating keeps Chromium's worker running for minutes.
 */
async function ensureMenu() {
  const entry = { title: t('menuSendLink'), contexts: ['link'], targetUrlPatterns: ['http://*/*', 'https://*/*'] };
  try {
    await api.contextMenus.update(MENU_ID, entry);
  } catch {
    api.contextMenus.create({ id: MENU_ID, ...entry }, () => api.runtime.lastError);
  }
}

// Download events arrive in quick succession. Handling them one after another means a download counts once.
let queue = Promise.resolve();
function inOrder(task) {
  queue = queue.then(task).catch(() => {});
  return queue;
}

/**
 * `seen` maps a download id to `watching` (new, not a pass so far) or `done`. It is kept in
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
// Waiting for the name lets the viewer show it and keeps the viewer from covering that dialog.
async function consider(item, seen) {
  const isPass = isPassDownload(item) && (item.filename || item.state === 'complete');
  seen.set(item.id, isPass ? 'done' : 'watching');
  await saveSeen(seen);
  if (isPass) await openPass(downloadHandoff(item));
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
  if (handoff) openPass(handoff);
});

ensureMenu();
