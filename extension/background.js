// Notices passes and opens them in viewer.html, which does everything else. There is one viewer and one pass: a new
// pass takes the place of the one before. Only private windows of Firefox have their own. Nothing about a pass is logged or written to disk. storage.session lives in
// memory. It holds the numbers of downloads that have been looked at, and the pass for as long as the viewer is open.

import { api } from './lib/api.js';
import { serve } from './lib/bridge.js';
import { filenameFrom, isPassDownload, isPassResponse } from './lib/detect.js';
import { downloadHandoff, linkHandoff } from './lib/handoff.js';
import { t } from './lib/i18n.js';
import { MAX_ARCHIVE_BYTES } from './lib/protocol.js';

/** Only Firefox lets extensions read answers. */
const isFirefox = api.webRequest?.filterResponseData !== undefined;
const MENU_ID = 'send-link';
const VIEWER = 'viewer.html';
// A download older than this when first reported is history being replayed, not something that just happened.
const FRESH_MILLIS = 60_000;
const MAX_REMEMBERED = 100;
/** How long a viewer may take to load before another one is opened. */
const LOADING_MILLIS = 5000;

// ---- The viewer ----

/**
 * `pass` is what the viewer shows, or will show once it has loaded. Kept under `key` so that reloading the page works.
 * Private windows of Firefox have a viewer of their own. Chromium shows pages of an extension in normal windows only.
 */
const normalViewer = { key: 'viewer', isPrivate: false, pass: null, tab: undefined, loadingSince: 0 };
const privateViewer = { ...normalViewer, key: 'privateViewer', isPrivate: true };
const viewerFor = (isPrivate) => (isFirefox && isPrivate ? privateViewer : normalViewer);
let nextId = Date.now(); // Ids of an earlier run of this script must not come back.

const isLoading = (viewer) => Date.now() - viewer.loadingSince < LOADING_MILLIS;

// Browsers stop this script after 30 seconds without work, while the viewer stays open.
const restored = Promise.all([normalViewer, privateViewer].map(async (viewer) => {
  const { [viewer.key]: kept } = await api.storage.session.get(viewer.key);
  if (kept) Object.assign(viewer, kept);
})).catch(() => {});

async function keepPass(viewer) {
  const { key, pass, tab } = viewer;
  if (!pass) return api.storage.session.remove(key);
  const keep = (kept) => api.storage.session.set({ [key]: { pass: kept, tab } });
  // There is room for 10 MB. Without its bytes, a larger pass has to be fetched again.
  return keep(pass).catch(() => (viewer.pass === pass ? keep({ ...pass, bytes: undefined }) : undefined)).catch(() => {});
}

/** Opens a tab in a window of the right kind, which is not always the one in front. */
async function openTab(url, { isPrivate }) {
  const windows = isFirefox ? await api.windows.getAll({ windowTypes: ['normal'] }) : [];
  const fitting = windows.filter(({ incognito }) => incognito === isPrivate);
  const window = fitting.find(({ focused }) => focused) ?? fitting.at(-1);
  await api.tabs.create({ url, ...(window ? { windowId: window.id } : {}) });
  if (window && !window.focused) await api.windows.update(window.id, { focused: true });
}

/** Shows the viewer, in its tab if it is open. `tabId` is a tab that turns into the viewer. */
async function showViewer(viewer, message, tabId) {
  const url = api.runtime.getURL(VIEWER);
  if (tabId !== undefined) {
    viewer.loadingSince = Date.now();
    // In place of the pass, so that Back leads to the page with the link. An older viewer closes itself.
    if (await api.tabs.update(tabId, { url, loadReplace: true }).then(() => true, () => false)) return;
  } else {
    // Fails if nobody listens. A viewer that is still loading does not answer.
    const open = await api.runtime.sendMessage({ ...message, isPrivate: viewer.isPrivate }).catch(() => null);
    if (open) {
      const tab = await api.tabs.update(open.tabId, { active: true });
      await api.windows.update(tab.windowId, { focused: true });
      return;
    }
    if (isLoading(viewer)) return; // It will ask for the pass.
  }
  viewer.loadingSince = Date.now();
  await openTab(url, viewer);
}

/** `isPrivate` tells whether the pass comes from a private window. */
async function openPass(handoff, isPrivate, tabId) {
  await restored;
  const viewer = viewerFor(isPrivate);
  viewer.pass = { ...handoff, id: (nextId += 1) };
  keepPass(viewer);
  return showViewer(viewer, { do: 'show', pass: viewer.pass }, tabId);
}

api.runtime.onMessage.addListener((message, sender, answer) => {
  if (message.do !== 'ready') return undefined;
  restored.then(() => {
    const viewer = viewerFor(sender.tab.incognito);
    viewer.loadingSince = 0;
    viewer.tab = sender.tab.id;
    if (viewer.pass) keepPass(viewer);
    answer({ pass: viewer.pass });
  });
  return true; // The answer comes later.
});

// Whoever closes the tab is done with the pass.
api.tabs.onRemoved.addListener(async (tabId) => {
  await restored;
  const viewer = [normalViewer, privateViewer].find(({ tab }) => tab === tabId);
  if (!viewer || isLoading(viewer)) return;
  viewer.pass = null;
  await keepPass(viewer);
});

api.action.onClicked.addListener((tab) => showViewer(viewerFor(tab?.incognito), { do: 'focus' }));

api.runtime.onInstalled.addListener(({ reason }) => {
  if (reason === 'install') showViewer(normalViewer, { do: 'focus' });
});

// Chromium restarts the extension when its access to files is switched, which closes the viewer.
api.storage.local.get('switching').then(async ({ switching }) => {
  if (!switching || !await api.extension.isAllowedFileSchemeAccess()) return;
  await api.storage.local.remove('switching');
  await showViewer(normalViewer, { do: 'focus' });
});

if (isFirefox) serve(); // For the viewer in Firefox.

// ---- Firefox: opening passes instead of downloading them ----

const header = (details, name) => details.responseHeaders.find((entry) => entry.name.toLowerCase() === name)?.value ?? '';

/** How Firefox calls it when the user stops loading, closes the tab or goes elsewhere. */
const LEFT = 'NS_BINDING_ABORTED';
/** For each request that is being read, what to call with its error, or undefined if it is complete. */
const endings = new Map();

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

  const filename = filenameFrom(disposition, details.url);
  // A frame is part of a page that must stay.
  const show = (found) => openPass({ kind: 'file', url: details.url, filename, ...found }, details.incognito,
    details.type === 'main_frame' ? details.tabId : undefined);
  const filter = api.webRequest.filterResponseData(details.requestId);
  let chunks = [];
  let size = 0;
  filter.ondata = ({ data }) => {
    size += data.byteLength;
    if (size <= MAX_ARCHIVE_BYTES) {
      chunks.push(data);
      return;
    }
    // Not every site says the size first. The user still gets the download, if the site hands it out again.
    chunks = [];
    filter.onstop = filter.ondata = null;
    filter.close();
    if (details.method === 'GET') save(details.url, filename, details.incognito);
    show({ problem: 'too_large' });
  };
  // Called for every end, also when the connection breaks or the user closes the tab. What it was comes separately.
  const ended = new Promise((resolve) => { endings.set(details.requestId, resolve); });
  filter.onstop = async () => {
    filter.close();
    const error = await ended;
    if (error === LEFT) return;
    if (error) {
      show({ problem: 'broken' });
      return;
    }
    const file = new Blob(chunks, { type: 'application/octet-stream' });
    saveFile(file, filename, details.incognito);
    show({ bytes: new Uint8Array(await file.arrayBuffer()) });
  };
  filter.onerror = async () => { if (await ended !== LEFT) show({ problem: 'broken' }); };
  // The body only gets here if the browser would show it. Nobody sees the empty page.
  const kept = details.responseHeaders.filter(({ name }) => !['content-type', 'content-disposition'].includes(name.toLowerCase()));
  return { responseHeaders: [...kept, { name: 'Content-Type', value: 'text/html' }] };
}

/** The download that the user asked for. One from a private window must not show up in the normal list. */
async function save(url, filename, incognito) {
  const as = (name) => api.downloads.download({ url, filename: name, saveAs: false, incognito });
  await as(filename ?? 'pass.pkpass').catch(() => as('pass.pkpass')).catch(() => {});
}

async function saveFile(file, filename, incognito) {
  const url = URL.createObjectURL(file);
  await save(url, filename, incognito);
  setTimeout(() => URL.revokeObjectURL(url), 20_000);
}

if (isFirefox) {
  const pages = { urls: ['http://*/*', 'https://*/*'], types: ['main_frame', 'sub_frame'] };
  api.webRequest.onHeadersReceived.addListener(takeResponse, pages, ['blocking', 'responseHeaders']);
  for (const event of [api.webRequest.onCompleted, api.webRequest.onErrorOccurred]) {
    event.addListener(({ requestId, error }) => {
      endings.get(requestId)?.(error);
      endings.delete(requestId);
    }, pages);
  }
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
  if (isPass) await openPass(downloadHandoff(item), item.incognito);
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

api.contextMenus.onClicked.addListener((info, tab) => {
  const handoff = info.menuItemId === MENU_ID ? linkHandoff(info.linkUrl) : null;
  if (handoff) openPass(handoff, tab?.incognito);
});

ensureMenu();
