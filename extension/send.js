// The send page. A pass lives only in this tab's memory, for at most 15 minutes.

import { api } from './lib/api.js';
import { baseName, looksLikeZip } from './lib/detect.js';
import { fetchPass } from './lib/fetchpass.js';
import { linkHandoff, originPattern } from './lib/handoff.js';
import { localize, t } from './lib/i18n.js';
import * as pairings from './lib/pairings.js';
import { CompanionError, MAX_ARCHIVE_BYTES, newTransferId, parseAddress, send } from './lib/protocol.js';

const KEEP_MILLIS = 15 * 60_000;
const RETRY_MILLIS = 2000;
const FETCH_TIMEOUT_MILLIS = 60_000;
// The hello request gives up after 5 s. An attempt that runs longer is uploading.
const UPLOADING_MILLIS = 5500;

const $ = (id) => document.getElementById(id);
const ui = Object.fromEntries(['form', 'item', 'item-name', 'item-detail', 'source', 'file', 'link-row', 'link',
  'phones', 'address-row', 'address-label', 'address', 'address-error', 'status', 'send', 'retry', 'again', 'cancel',
  'pair-link'].map((id) => [id, $(id)]));

/** What is to be sent: `{kind: 'file', url, origin, filename, bytes}` or `{kind: 'text', text}`. */
let item = null;
/** The fetch or transfer in progress. Replacing or clearing it abandons the old one. */
let job = null;
let expiry;
/** True when there was no handoff, so the user chooses what to send here. */
let manual = true;
let phones = [];
let selectedId = null;
let phonesLoaded = false;

const state = () => ui.status.dataset.state;
const busy = () => ['fetching', 'sending', 'waiting'].includes(state());
const selectedPhone = () => phones.find((phone) => phone.id === selectedId);

function setStatus(next, message, reason = '') {
  ui.status.dataset.state = next;
  ui.status.dataset.reason = reason;
  ui.status.textContent = message;
  render();
}

function render() {
  const current = state();
  const reason = ui.status.dataset.reason;
  const working = busy();

  ui.item.hidden = !(item?.kind === 'file' && !item.typed);
  if (!ui.item.hidden) {
    ui['item-name'].textContent = item.filename || t('unnamedPass');
    ui['item-detail'].textContent = item.host ? t('fromSite', item.host) : '';
  } else {
    ui['item-name'].textContent = '';
    ui['item-detail'].textContent = '';
  }

  const final = current === 'error' && (reason === 'too_large' || reason === 'unsupported');
  ui.source.hidden = working || !(manual || current === 'pick' || final);
  ui['link-row'].hidden = working || !(manual || item?.kind === 'text' || item?.typed);

  ui.phones.hidden = phones.length < 2;
  ui['address-row'].hidden = phones.length === 0;

  const sendable = item !== null && (item.kind === 'text' || item.bytes !== undefined || item.url !== null || item.typed);
  ui.send.hidden = !(current === 'idle' || current === 'pick');
  ui.send.disabled = ui.send.hidden || !sendable || phones.length === 0;
  ui.retry.hidden = !(current === 'error' && (reason === 'unrecognized' || reason === 'protocol') && item && phones.length);
  ui.again.hidden = !(current === 'sent' && item && phones.length);
  ui.cancel.hidden = !working;

  ui['pair-link'].hidden = !phonesLoaded;
  ui['pair-link'].textContent = phones.length ? t('managePhones') : t('pairPhone');
  ui['pair-link'].className = phones.length ? '' : 'button primary';
}

/** The resting status for whatever is currently loaded. */
function showReady() {
  if (phonesLoaded && phones.length === 0) setStatus('idle', t('statusNoPhone'), 'no_phone');
  else if (!item) setStatus('idle', t('statusChoose'));
  else if (item.kind === 'file' && !item.bytes && !item.url && !item.typed) showPick('no_url');
  else if (item.kind === 'file' && !item.bytes && item.origin) setStatus('idle', t('statusReadyFetch'));
  else setStatus('idle', t('statusReady'));
}

function showPick(reason, { picked = false } = {}) {
  let message;
  if (reason === 'denied') message = t('pickDenied');
  else if (reason === 'too_large') message = t('pickTooLarge');
  else if (reason === 'not_zip') message = picked ? t('pickNotPass') : t('pickNotPassFetched');
  else if (reason === 'fetch') message = picked ? t('pickUnreadable') : t('pickFetchFailed');
  else message = item?.downloaded ? t('pickDownloaded') : t('pickLink');
  setStatus('pick', message, reason);
}

function showError(reason) {
  const messages = {
    unrecognized: () => t('errorUnrecognized'),
    protocol: () => t('errorProtocol'),
    too_large: () => t('errorTooLarge'),
    unsupported: () => t('errorUnsupported'),
    storage: () => t('errorStorage'),
  };
  const known = Object.hasOwn(messages, reason) ? reason : 'protocol';
  setStatus('error', messages[known](), known);
}

function abandonJob() {
  if (!job) return;
  clearTimeout(job.timer);
  job.abort.abort();
  job = null;
}

/** Replaces what is to be sent and restarts the 15 minutes. */
function keep(next, since = Date.now()) {
  abandonJob();
  clearTimeout(expiry);
  item = next;
  if (next) {
    next.expiresAt = since + KEEP_MILLIS;
    expiry = setTimeout(expire, Math.max(0, next.expiresAt - Date.now()));
  }
}

function expire() {
  if (!item) return;
  keep(null);
  manual = true;
  ui.file.value = '';
  ui.link.value = '';
  setStatus('idle', t('statusExpired'), 'expired');
}

function fromHandoff(handoff, typed = false) {
  if (handoff.kind === 'text') return { kind: 'text', text: handoff.text };
  const origin = originPattern(handoff.url);
  return {
    kind: 'file',
    url: origin ? handoff.url : null,
    origin,
    host: origin ? new URL(handoff.url).hostname : null,
    filename: handoff.filename ?? null,
    downloaded: handoff.downloaded === true,
    typed,
  };
}

/** Downloads the pass if that has not happened yet. Resolves to true when there is something to send. */
async function load(permission) {
  const current = item;
  if (current.kind === 'text' || current.bytes) return true;
  if (!current.url) {
    showPick('no_url');
    return false;
  }
  const own = { abort: new AbortController() };
  job = own;
  setStatus('fetching', t('statusFetching'));
  const granted = await Promise.resolve(permission).catch(() => false);
  if (job !== own) return false;
  if (!granted) {
    job = null;
    showPick('denied');
    return false;
  }
  try {
    const signal = AbortSignal.any([own.abort.signal, AbortSignal.timeout(FETCH_TIMEOUT_MILLIS)]);
    const { bytes, filename } = await fetchPass(current.url, { maxBytes: MAX_ARCHIVE_BYTES, signal });
    if (job !== own) return false;
    current.bytes = bytes;
    current.filename = filename ?? current.filename;
    return true;
  } catch (error) {
    if (job !== own) return false;
    job = null;
    // Some links work once. The URL is not tried again.
    current.url = null;
    current.origin = null;
    current.typed = false;
    showPick(error.reason ?? 'fetch');
    return false;
  }
}

function deliver(transferId) {
  abandonJob();
  item.transferId = transferId;
  job = { transferId, abort: new AbortController(), running: false, timer: undefined };
  attempt();
}

/** One try. Never runs twice at once for the same transfer. */
async function attempt() {
  const own = job;
  if (!own?.transferId || own.running) return;
  clearTimeout(own.timer);
  const phone = selectedPhone();
  if (!phone) {
    abandonJob();
    showReady();
    return;
  }
  own.running = true;
  const sending = () => setStatus('sending', t('statusSending', phone.name));
  // While waiting, the text stays put unless the attempt gets as far as uploading.
  const uploading = state() === 'waiting' ? setTimeout(sending, UPLOADING_MILLIS) : undefined;
  if (state() !== 'waiting') sending();

  const content = item.kind === 'text' ? { text: item.text } : { bytes: item.bytes, filename: item.filename };
  let outcome;
  try {
    outcome = await send({
      ...content,
      address: phone.address,
      key: phone.key,
      transferId: own.transferId,
      signal: own.abort.signal,
    });
  } catch (error) {
    outcome = error instanceof CompanionError ? error.reason : 'protocol';
  }
  clearTimeout(uploading);
  own.running = false;
  if (job !== own) return;

  if (outcome === 'received') {
    job = null;
    setStatus('sent', t('statusSent'));
  } else if (outcome === 'unreachable' || outcome === 'busy') {
    const message = outcome === 'busy' ? `${t('statusWaiting')} ${t('statusWaitingBusy')}` : t('statusWaiting');
    // Setting the same text again would make screen readers repeat it every two seconds.
    if (state() !== 'waiting' || ui.status.dataset.reason !== outcome) setStatus('waiting', message, outcome);
    own.timer = setTimeout(attempt, RETRY_MILLIS);
  } else {
    job = null;
    showError(outcome);
  }
}

/** Saves what is in the address field. False if it is not a usable address. */
function takeAddress() {
  const phone = selectedPhone();
  if (!phone) return false;
  const address = parseAddress(ui.address.value);
  ui['address-error'].hidden = address !== null;
  ui.address.setAttribute('aria-invalid', String(address === null));
  if (!address) return false;
  ui.address.value = address;
  if (address !== phone.address) {
    phone.address = address;
    pairings.updateAddress(phone.id, address).catch(() => {});
    renderPhones();
  }
  return true;
}

function showAddress() {
  const phone = selectedPhone();
  ui['address-label'].textContent = phone ? t('addressOf', phone.name) : '';
  ui.address.value = phone?.address ?? '';
  ui.address.setAttribute('aria-invalid', 'false');
  ui['address-error'].hidden = true;
}

function renderPhones() {
  for (const old of ui.phones.querySelectorAll('label')) old.remove();
  for (const phone of phones) {
    const label = document.createElement('label');
    label.className = 'choice';
    const radio = document.createElement('input');
    radio.type = 'radio';
    radio.name = 'phone';
    radio.value = phone.id;
    radio.checked = phone.id === selectedId;
    const text = document.createElement('span');
    const name = document.createElement('span');
    name.className = 'choice-name';
    name.textContent = phone.name;
    const address = document.createElement('span');
    address.className = 'muted';
    address.textContent = phone.address;
    text.append(name, address);
    label.append(radio, text);
    ui.phones.append(label);
  }
}

async function refreshPhones() {
  const known = new Set(phones.map((phone) => phone.id));
  const previous = selectedPhone();
  let listed;
  try {
    listed = await pairings.list();
  } catch {
    showError('storage');
    return;
  }
  const first = !phonesLoaded;
  phones = listed;
  phonesLoaded = true;
  // A pass that is on its way must never switch to another phone by itself.
  const interrupted = busy() && previous && !selectedPhone();
  if (interrupted) abandonJob();
  // A phone that was just paired is the one the user wants. Otherwise keep the choice.
  const added = busy() && !interrupted ? [] : phones.filter((phone) => !known.has(phone.id));
  if (added.length) selectedId = added.at(-1).id;
  else if (!selectedPhone()) selectedId = phones.at(-1)?.id ?? null;
  renderPhones();
  const current = selectedPhone();
  // Do not overwrite what is being typed.
  if (current?.id !== previous?.id || current?.name !== previous?.name
    || (current?.address !== previous?.address && document.activeElement !== ui.address)) showAddress();
  const reason = ui.status.dataset.reason;
  if (interrupted) showReady();
  else if (!first && state() === 'idle' && (reason === 'no_phone' || phones.length === 0)) showReady();
  else render();
}

async function takeFile(file) {
  if (!file || busy()) return;
  ui.link.value = '';
  keep(null);
  if (file.size > MAX_ARCHIVE_BYTES) {
    showPick('too_large', { picked: true });
    return;
  }
  let bytes;
  try {
    bytes = new Uint8Array(await file.arrayBuffer());
  } catch {
    showPick('fetch', { picked: true });
    return;
  }
  if (!looksLikeZip(bytes)) {
    showPick('not_zip', { picked: true });
    return;
  }
  keep({ kind: 'file', bytes, url: null, filename: baseName(file.name) });
  showReady();
}

ui.send.addEventListener('click', (event) => {
  event.preventDefault();
  if (!item || !takeAddress()) {
    ui.address.focus();
    return;
  }
  // Nothing may be awaited before this: browsers only show the prompt while the click is being handled.
  const permission = item.kind === 'file' && !item.bytes && item.origin
    ? api.permissions.request({ origins: [item.origin] }) : null;
  load(permission).then((ready) => {
    if (ready) deliver(newTransferId());
  });
});
ui.form.addEventListener('submit', (event) => event.preventDefault());
ui.retry.addEventListener('click', () => {
  if (takeAddress()) deliver(item.transferId);
});
ui.again.addEventListener('click', () => {
  if (takeAddress()) deliver(newTransferId());
});
ui.cancel.addEventListener('click', () => {
  abandonJob();
  setStatus('idle', t('statusCancelled'), 'cancelled');
});

ui.file.addEventListener('change', () => {
  const [file] = ui.file.files;
  takeFile(file).finally(() => {
    // So that choosing the same file again is noticed.
    ui.file.value = '';
  });
});
ui.link.addEventListener('input', () => {
  const value = ui.link.value.trim();
  keep(value ? fromHandoff(linkHandoff(value) ?? { kind: 'text', text: value }, true) : null);
  showReady();
});

ui.phones.addEventListener('change', (event) => {
  selectedId = event.target.value;
  showAddress();
  attempt();
});
ui.address.addEventListener('change', () => {
  if (takeAddress()) attempt();
});

const carriesFile = (event) => event.dataTransfer?.types.includes('Files');
document.addEventListener('dragover', (event) => {
  if (!carriesFile(event)) return;
  event.preventDefault();
  document.body.classList.toggle('dragging', !busy());
});
document.addEventListener('dragleave', (event) => {
  if (!event.relatedTarget) document.body.classList.remove('dragging');
});
document.addEventListener('drop', (event) => {
  if (!carriesFile(event)) return;
  // Without this the browser would open the file instead.
  event.preventDefault();
  document.body.classList.remove('dragging');
  takeFile(event.dataTransfer.files[0]);
});

document.addEventListener('visibilitychange', () => {
  if (document.visibilityState !== 'visible') return;
  // Timers in hidden tabs run late, so check and try at once.
  if (item && Date.now() >= item.expiresAt) expire();
  refreshPhones();
  attempt();
});
new BroadcastChannel('passcatcher-companion').addEventListener('message', () => refreshPhones());

/** Reads the handoff once. The key leaves the address bar and the data leaves storage right away. */
async function takeHandoff() {
  const key = location.hash.slice(1);
  if (key) history.replaceState(null, '', location.pathname);
  if (!/^[0-9a-f]{32}$/.test(key)) return null;
  const name = `handoff:${key}`;
  const handoff = (await api.storage.session.get(name))[name];
  await api.storage.session.remove(name);
  return handoff ?? null;
}

async function start() {
  localize();
  const handoff = await takeHandoff();
  if (handoff && Date.now() - handoff.at < KEEP_MILLIS) {
    manual = false;
    keep(fromHandoff(handoff), handoff.at);
    if (item.kind === 'text') ui.link.value = item.text;
  }
  await refreshPhones();
  if (state() !== 'error') showReady();
}

start();
