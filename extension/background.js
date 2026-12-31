// Does all the work, so that it goes on when the popup closes: downloads, context menu, pairing and sending.
// Nothing about a pass is logged or written to disk. storage.session lives in memory and only holds the
// numbers of downloads that have been looked at, and whether a pass was being kept.

import { api } from './lib/api.js';
import { isPassDownload, looksLikeZip } from './lib/detect.js';
import { PassFileError, fetchPass } from './lib/fetchpass.js';
import { truncateUtf8 } from './lib/format.js';
import { downloadHandoff, fileUrl, linkHandoff, originPattern, typedHandoff } from './lib/handoff.js';
import { t } from './lib/i18n.js';
import * as pairings from './lib/pairings.js';
import { CompanionError, pair, parseAddress, send } from './lib/protocol.js';
import { Transfers } from './lib/transfers.js';

const MENU_ID = 'send-link';
// A download older than this when first reported is history being replayed, not something that just happened.
const FRESH_MILLIS = 60_000;
const MAX_REMEMBERED = 100;
const NAME_BYTES = 64;
// Browsers stop an idle background after 30 seconds. Calling an extension API restarts that clock.
const KEEP_ALIVE_MILLIS = 20_000;

// ---- State shown in the popup ----

const windows = new Set();
/** The window in which Send was last clicked. */
let sender;
/** `{state: 'idle' | 'pairing' | 'paired' | 'error', reason, name}` */
let pairing = { state: 'idle', reason: '' };
/** What became of a pass that is no longer there: `expired` or `lost`. */
let notice = null;
let storageFailed = false;
/** Whether the marker of an earlier run has been read, and what it says now. */
let started = false;
let marked;
/** Items that a window has already shown as sent. */
let shownAsSent = new Set();
let keepAlive;

const transfers = new Transfers({
  send,
  fetchPass: (url, options) => (url.startsWith('blob:') ? readBlob(url, options) : fetchPass(url, options)),
  readDownload,
  listPhones: pairings.list,
  hasAccess: (origin) => api.permissions.contains({ origins: [origin] }),
  changed: publish,
  expired: () => { notice = 'expired'; },
});

/**
 * Whether finished downloads can be read from disk: `on`, `off` (the user can turn it on) or `none` (Firefox has no
 * such thing). Changing it restarts the extension, so asking once is enough.
 */
let fileAccess = 'none';
const fileAccessKnown = (async () => {
  if (!api.runtime.getManifest().host_permissions?.includes('file:///*')) return;
  fileAccess = await api.extension.isAllowedFileSchemeAccess() ? 'on' : 'off';
  publish();
})().catch(() => {});

/** `select` is the item that this window has just added. */
function post(port, select) {
  try {
    port.postMessage({ ...transfers.snapshot(), pairing, notice, storageFailed, fileAccess, select });
  } catch {
    windows.delete(port); // It is closing.
  }
}

const popupIsOpen = () => [...windows].some((port) => port.name === 'popup');

function publish() {
  for (const port of windows) post(port);

  if (transfers.size > 0 && !keepAlive) {
    keepAlive = setInterval(() => api.runtime.getPlatformInfo(), KEEP_ALIVE_MILLIS);
  } else if (transfers.size === 0 && keepAlive) {
    clearInterval(keepAlive);
    keepAlive = undefined;
  }
  // The marker stays until the user has seen that something was lost, even if this script stops before that.
  const mark = transfers.unsent > 0 || notice === 'lost';
  if (started && mark !== marked) {
    marked = mark;
    if (mark) api.storage.session.set({ keeping: true });
    else api.storage.session.remove('keeping');
  }

  const { items } = transfers.snapshot();
  const states = items.map((item) => item.state);
  const sent = items.filter((item) => item.state === 'sent').map((item) => item.id);
  shownAsSent = new Set(sent.filter((id) => popupIsOpen() || shownAsSent.has(id)));
  const open = states.filter((entry) => entry !== 'sent').length;
  if (notice === 'lost' || states.some((entry) => entry === 'pick' || entry === 'error')) badge('!', '#b91c1c');
  else if (open > 0) badge(String(open), '#4f46e5');
  else badge(sent.length > shownAsSent.size ? '✓' : '', '#15803d');
}

let shownBadge;
function badge(text, color) {
  if (text === shownBadge) return;
  shownBadge = text;
  api.action.setBadgeText({ text });
  api.action.setBadgeTextColor({ color: '#ffffff' });
  api.action.setBadgeBackgroundColor({ color });
}

/** Browsers may refuse, for example without a focused window. Then the badge has to do. */
function showPopup() {
  if (popupIsOpen()) return;
  try {
    Promise.resolve(api.action.openPopup()).catch(() => {});
  } catch {
    // Not available.
  }
}

function receive(handoff) {
  notice = null;
  transfers.add(handoff);
  showPopup();
}

// ---- Getting the file ----

/** Waits for the download to finish, then reads the file. Never touches any other file. */
async function readDownload(id, { maxBytes, signal }) {
  for (;;) {
    signal.throwIfAborted();
    const [item] = await api.downloads.search({ id });
    if (!item || item.state === 'interrupted') throw new PassFileError('fetch');
    if (item.state === 'complete') {
      if (item.fileSize > maxBytes) throw new PassFileError('too_large');
      return fetchPass(fileUrl(item.filename), { maxBytes, signal });
    }
    await new Promise((resolve) => setTimeout(resolve, 250));
  }
}

/** Runs in a page of the site: only that can read what it has made. Returns base64, the size if too large, or null. */
async function readInPage(url, maxBytes) {
  try {
    const blob = await (await fetch(url)).blob();
    if (blob.size > maxBytes) return blob.size;
    return await new Promise((resolve) => {
      const reader = new FileReader();
      reader.onload = () => resolve(reader.result.slice(reader.result.indexOf(',') + 1));
      reader.onerror = () => resolve(null);
      reader.readAsDataURL(blob);
    });
  } catch {
    return null; // Made by another tab, or already deleted.
  }
}

/** A file that a page has made itself. Works as long as the page is open and has not deleted it. */
async function readBlob(url, { maxBytes, signal }) {
  for (const tab of await api.tabs.query({ url: originPattern(url) })) {
    const results = await api.scripting.executeScript({
      target: { tabId: tab.id, allFrames: true }, func: readInPage, args: [url, maxBytes],
    }).catch(() => []);
    signal.throwIfAborted();
    const found = results.map(({ result }) => result).find((result) => typeof result === 'string' || result > 0);
    if (typeof found === 'number') throw new PassFileError('too_large');
    if (found === undefined) continue;
    const bytes = bytesFrom(found);
    if (!looksLikeZip(bytes)) throw new PassFileError('not_zip');
    return { bytes, filename: null };
  }
  throw new PassFileError('fetch');
}

// Chromium cannot pass bytes between pages of an extension, only text.
function bytesFrom(base64) {
  const text = atob(base64);
  const bytes = new Uint8Array(text.length);
  for (let i = 0; i < text.length; i += 1) bytes[i] = text.charCodeAt(i);
  return bytes;
}

// ---- Commands from the popup ----

/** Changes of the phones happen one after another, and commands wait for them: "Retry" needs the new address. */
let phoneWork = Promise.resolve();

async function pairPhone({ address, code, name }) {
  if (pairing.state === 'pairing') return;
  const set = (state, reason = '', phone = null) => {
    pairing = { state, reason, name: phone };
    publish();
  };
  set('pairing');
  // The key must be saved even if the popup closes now: the phone already counts this browser as paired.
  try {
    const reply = await pair({ address, code, browserName: name });
    if (reply.result !== 'paired') {
      set('error', reply.result);
      return;
    }
    const phone = truncateUtf8(reply.phoneName.trim(), NAME_BYTES) || t('defaultPhoneName');
    await pairings.add({ name: phone, address, key: reply.key });
    api.storage.session.remove('draft');
    pairing = { state: 'paired', reason: '', name: phone };
    await changePhones(() => {}, true);
  } catch (error) {
    set('error', error instanceof CompanionError ? error.reason : 'storage');
  }
}

function changePhones(work, paired = false) {
  phoneWork = phoneWork.then(async () => {
    try {
      await work();
      storageFailed = false;
      await transfers.loadPhones(paired);
    } catch {
      storageFailed = true;
      publish();
    }
  });
  return phoneWork;
}

/** Adds something that the window at `port` shows from now on. */
function addFrom(port, add) {
  notice = null;
  const id = add();
  if (id !== null) post(port, id);
  return id;
}

const commands = {
  start: ({ id, phoneId }, port) => {
    sender = port;
    return transfers.start(id, phoneId);
  },
  granted: () => transfers.accessGranted(),
  denied: ({ origin }) => transfers.accessDenied(origin),
  cancel: ({ id }) => transfers.cancel(id),
  retry: ({ id }) => transfers.retry(id),
  again: ({ id }) => transfers.again(id),
  remove: ({ id }) => transfers.remove(id),
  choosePhone: ({ id, phoneId }) => transfers.choosePhone(id, phoneId),
  link: ({ text, phoneId }, port) => {
    sender = port;
    return transfers.start(addFrom(port, () => transfers.add(typedHandoff(text))), phoneId);
  },
  file: ({ id, filename, data }, port) => {
    addFrom(port, () => transfers.addFile(id, bytesFrom(data), filename));
  },
  pair: pairPhone,
  forgetPairing: () => {
    if (pairing.state === 'pairing') return;
    pairing = { state: 'idle', reason: '' };
    publish();
  },
  address: ({ phoneId, address }) => {
    const valid = parseAddress(address);
    return valid && changePhones(() => pairings.updateAddress(phoneId, valid));
  },
  rename: ({ phoneId, name }) => changePhones(() => pairings.rename(phoneId, name)),
  removePhone: ({ phoneId }) => changePhones(() => pairings.remove(phoneId)),
};

const CHANGES_PHONES = ['address', 'rename', 'removePhone'];

api.runtime.onConnect.addListener((port) => {
  windows.add(port);
  port.onMessage.addListener((message) => {
    if (!Object.hasOwn(commands, message.do)) return;
    // Changes of the phones join the queue at once, so that whatever comes next waits for them. The others are not
    // part of the queue: a download or pairing must not hold up everything else.
    if (CHANGES_PHONES.includes(message.do)) commands[message.do](message);
    else phoneWork.then(() => { commands[message.do](message, port); });
  });
  port.onDisconnect.addListener(() => {
    windows.delete(port);
    if (windows.size > 0) return;
    // What the last window has shown need not be shown again.
    notice = null;
    if (pairing.state === 'paired' || pairing.state === 'error') pairing = { state: 'idle', reason: '' };
    if (transfers.snapshot().phonesLoaded) storageFailed = false;
    publish();
  });
  publish();
  if (storageFailed) changePhones(() => {}); // Perhaps it works now.
});

// Chromium closes the popup for its question. After a yes the popup comes back to show how it goes. A no is not
// reported to anyone then: the pass stays as it is, and the popup offers Send and the file again.
api.permissions.onAdded.addListener(async () => {
  const asked = transfers.snapshot().items.some((item) => item.state === 'asking');
  if (asked && !windows.has(sender)) showPopup();
  await transfers.accessGranted();
});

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
// Waiting for the name lets the popup show it and keeps the popup from covering that dialog.
async function consider(item, seen) {
  if (isPassDownload(item) && (item.filename || item.state === 'complete')) {
    seen.set(item.id, 'done');
    await saveSeen(seen);
    await fileAccessKnown;
    receive(downloadHandoff(item, fileAccess === 'on'));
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

// Before Firefox 149 the popup only opens while the click is being handled, so nothing may be awaited here.
api.contextMenus.onClicked.addListener((info) => {
  const handoff = info.menuItemId === MENU_ID ? linkHandoff(info.linkUrl) : null;
  if (handoff) receive(handoff);
});

// ---- Start of the background script ----

// If a pass was being kept, the browser has stopped the script in spite of everything, for example after a crash.
api.storage.session.get('keeping').then(({ keeping }) => {
  started = true;
  marked = keeping === true;
  if (marked && transfers.size === 0) notice = 'lost';
  publish();
});
changePhones(() => {});
ensureMenu();
