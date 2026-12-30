// Does all the work, so that it goes on when the popup closes: downloads, context menu, pairing and sending.
// Nothing about a pass is logged or written to disk. storage.session lives in memory and only holds the
// numbers of downloads that have been looked at, and whether a pass was being kept.

import { api } from './lib/api.js';
import { isPassDownload } from './lib/detect.js';
import { fetchPass } from './lib/fetchpass.js';
import { truncateUtf8 } from './lib/format.js';
import { downloadHandoff, linkHandoff, typedHandoff } from './lib/handoff.js';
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
/** `{state: 'idle' | 'pairing' | 'paired' | 'error', reason, name}` */
let pairing = { state: 'idle', reason: '' };
/** What became of a pass that is no longer there: `expired` or `lost`. */
let notice = null;
let storageFailed = false;
/** Items that a window has already shown as sent. */
let shownAsSent = new Set();
let keepAlive;

const transfers = new Transfers({
  send,
  fetchPass,
  listPhones: pairings.list,
  hasAccess: (origin) => api.permissions.contains({ origins: [origin] }),
  changed: publish,
  expired: () => { notice = 'expired'; },
});

function publish() {
  const state = { ...transfers.snapshot(), pairing, notice, storageFailed };
  for (const port of windows) port.postMessage(state);

  if (transfers.size > 0 && !keepAlive) {
    keepAlive = setInterval(() => api.runtime.getPlatformInfo(), KEEP_ALIVE_MILLIS);
    api.storage.session.set({ keeping: true });
  } else if (transfers.size === 0 && keepAlive) {
    clearInterval(keepAlive);
    keepAlive = undefined;
    api.storage.session.remove('keeping');
  }

  const states = state.items.map((item) => item.state);
  const sent = state.items.filter((item) => item.state === 'sent').map((item) => item.id);
  shownAsSent = new Set(sent.filter((id) => windows.size > 0 || shownAsSent.has(id)));
  const open = states.filter((entry) => entry !== 'sent').length;
  if (states.some((entry) => entry === 'pick' || entry === 'error')) badge('!', '#b91c1c');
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
  if ([...windows].some((port) => port.name === 'popup')) return;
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

// ---- Commands from the popup ----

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
    pairing = { state: 'paired', reason: '', name: phone };
    await transfers.loadPhones(true);
  } catch (error) {
    set('error', error instanceof CompanionError ? error.reason : 'storage');
  }
}

async function changePhones(work) {
  try {
    await work;
    storageFailed = false;
    await transfers.loadPhones();
  } catch {
    storageFailed = true;
    publish();
  }
}

const commands = {
  start: ({ id }) => transfers.start(id),
  granted: () => transfers.accessGranted(),
  denied: ({ id }) => transfers.accessDenied(id),
  cancel: ({ id }) => transfers.cancel(id),
  retry: ({ id }) => transfers.retry(id),
  again: ({ id }) => transfers.again(id),
  remove: ({ id }) => transfers.remove(id),
  choosePhone: ({ id, phoneId }) => transfers.choosePhone(id, phoneId),
  link: ({ text, phoneId }) => {
    notice = null;
    const id = transfers.add(typedHandoff(text));
    if (phoneId) transfers.choosePhone(id, phoneId);
    return transfers.start(id);
  },
  // Chromium cannot pass bytes between pages of an extension, only text.
  file: ({ id, filename, data }) => {
    notice = null;
    const text = atob(data);
    const bytes = new Uint8Array(text.length);
    for (let i = 0; i < text.length; i += 1) bytes[i] = text.charCodeAt(i);
    transfers.addFile(id, bytes, filename);
  },
  pair: pairPhone,
  forgetPairing: () => {
    if (pairing.state === 'pairing') return;
    pairing = { state: 'idle', reason: '' };
    publish();
  },
  address: ({ phoneId, address }) => {
    const valid = parseAddress(address);
    return valid && changePhones(pairings.updateAddress(phoneId, valid));
  },
  rename: ({ phoneId, name }) => changePhones(pairings.rename(phoneId, name)),
  removePhone: ({ phoneId }) => changePhones(pairings.remove(phoneId)),
};

api.runtime.onConnect.addListener((port) => {
  windows.add(port);
  port.onMessage.addListener((message) => {
    if (Object.hasOwn(commands, message.do)) commands[message.do](message);
  });
  port.onDisconnect.addListener(() => {
    windows.delete(port);
    if (windows.size > 0) return;
    // What the last window has shown need not be shown again.
    notice = null;
    if (pairing.state === 'paired' || pairing.state === 'error') pairing = { state: 'idle', reason: '' };
  });
  publish();
});

// Chromium closes the popup for its question. After a yes the popup comes back to show how it goes. A no is not
// reported to anyone then: the pass stays as it is, and the popup offers Send and the file again.
api.permissions.onAdded.addListener(async () => {
  const asked = transfers.snapshot().items.some((item) => item.state === 'asking');
  if (asked && windows.size === 0) showPopup();
  await transfers.accessGranted();
});

// ---- Downloads and links ----

async function createMenu() {
  await api.contextMenus.removeAll();
  api.contextMenus.create({
    id: MENU_ID,
    title: t('menuSendLink'),
    contexts: ['link'],
    targetUrlPatterns: ['http://*/*', 'https://*/*'],
  });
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
    receive(downloadHandoff(item));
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

api.runtime.onInstalled.addListener(() => inOrder(createMenu));
api.runtime.onStartup.addListener(() => inOrder(createMenu));

// ---- Start of the background script ----

// If a pass was being kept, the browser has stopped the script in spite of everything, for example after a crash.
api.storage.session.get('keeping').then(({ keeping }) => {
  if (!keeping || transfers.size > 0) return;
  notice = 'lost';
  api.storage.session.remove('keeping');
  publish();
});
changePhones();
