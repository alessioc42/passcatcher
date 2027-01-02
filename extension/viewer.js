// The page in which a pass opens. It shows one pass, gets the file if needed and sends it to the phone. It also has
// the setup and the settings. background.js opens it and hands over the pass.

import { api } from './lib/api.js';
import * as bridge from './lib/bridge.js';
import { baseName, looksLikeZip } from './lib/detect.js';
import { NAME_BYTES, browserAndSystem, formatCode, truncateUtf8 } from './lib/format.js';
import { hostOf, isInline, originPattern } from './lib/handoff.js';
import { localize, t } from './lib/i18n.js';
import * as ownPhones from './lib/phones.js';
import { CompanionError, DEFAULT_PORT, MAX_ARCHIVE_BYTES, normalizeCode, parseAddress } from './lib/protocol.js';
import { readDownload, readUrl } from './lib/source.js';
import { isDark, summarize } from './lib/summary.js';
import { Transfer } from './lib/transfer.js';

const FETCH_TIMEOUT_MILLIS = 60_000;
const ALL_SITES = ['https://*/*', 'http://*/*'];
const $ = (id) => document.getElementById(id);

/** Only Firefox can open passes before they become downloads, only Chromium can read finished ones. */
const opensDirectly = api.webRequest?.filterResponseData !== undefined;
/** What needs the key of a phone. */
const keeper = opensDirectly ? bridge.phones : ownPhones;

let phones = [];
let phonesFailed = false;
let phoneId = null;
/** `{allSites, files}`: what the user has allowed for good. */
let access = { allSites: false, files: false };

/**
 * The pass on screen, or null. `stage` is `ask` (the site has to be allowed), `opening`, `ready` or `problem` (the
 * user has to choose the file), `reason` tells more. A link has a `text` instead of a file.
 */
let pass = null;
let transfer = null;
let settingsOpen = false;
let pairingAnother = false;
/** The user wants to correct the address of the phone. */
let addressOpen = false;
/** `{state: '' | 'pairing' | 'error', reason, text}` */
let pairing = { state: '' };
/** Said once on the start page: a phone was connected or a file was not a pass. */
let notice = null;

// ------------------------------------------------------------------------------------------- the pass

/** Shows a pass in place of the one before. */
function open(next) {
  pass?.abort?.abort();
  transfer?.stop();
  if (pass?.logo) URL.revokeObjectURL(pass.logo);
  pass = { host: hostOf(next.url ?? next.text), ...next, summary: null, logo: null, abort: null, stage: 'opening', reason: '' };
  transfer = new Transfer({ send: keeper.deliver, changed: render });
  settingsOpen = pairingAnother = addressOpen = false;
  notice = null;
  if (next.text) setStage(pass, 'ready');
  else if (next.problem) setStage(pass, 'problem', next.problem);
  else if (next.bytes) take(pass, next.bytes);
  else load(pass);
}

function setStage(of, stage, reason = '') {
  if (of !== pass) return; // Another one has opened meanwhile.
  Object.assign(pass, { stage, reason });
  render();
}

const allowed = (origin) => api.permissions.contains({ origins: [origin] }).catch(() => false);

/** Gets the file in the best way there is. Asks the user only if there is no other. */
async function load(of) {
  const origin = originPattern(of.url);
  const onDisk = of.download !== undefined && access.files;
  if (!onDisk && !isInline(of.url)) {
    if (!origin) return setStage(of, 'problem', 'fetch');
    if (!await allowed(origin)) return setStage(of, 'ask');
  }
  if (of.abort || of !== pass) return undefined; // The click and the browser both report a yes.
  of.abort = new AbortController();
  setStage(of, 'opening');
  try {
    const signal = AbortSignal.any([of.abort.signal, AbortSignal.timeout(FETCH_TIMEOUT_MILLIS)]);
    const { bytes, filename } = onDisk ? await readDownload(of.download, signal) : await readUrl(of.url, signal);
    of.filename = filename ?? of.filename;
    return await take(of, bytes);
  } catch (error) {
    return setStage(of, 'problem', error.reason ?? 'fetch');
  }
}

async function take(of, bytes) {
  if (!looksLikeZip(bytes)) return setStage(of, 'problem', 'not_zip');
  if (bytes.length > MAX_ARCHIVE_BYTES) return setStage(of, 'problem', 'too_large');
  const summary = await summarize(bytes, [...new Set([document.documentElement.lang, ...navigator.languages])]);
  if (of !== pass) return undefined;
  if (summary.logo) of.logo = URL.createObjectURL(new Blob([summary.logo], { type: 'image/png' }));
  Object.assign(of, { bytes, summary });
  return setStage(of, 'ready');
}

/** Nothing may be awaited before the browser is asked: it only asks while the click is being handled. */
async function allow(origins) {
  await api.permissions.request({ origins }).catch(() => false);
  await accessChanged();
}

/** Also called when something is allowed or taken back in the browser's own settings. */
async function accessChanged() {
  await loadAccess();
  if (pass?.stage === 'ask') await load(pass);
  render();
}

async function loadAccess() {
  access = {
    allSites: await api.permissions.contains({ origins: ALL_SITES }).catch(() => false),
    files: !opensDirectly && await api.extension.isAllowedFileSchemeAccess() && await allowed('file:///*'),
  };
}

// ---------------------------------------------------------------------------------------------- texts

const phone = () => phones.find(({ id }) => id === phoneId) ?? phones.at(-1);

/** What the user has to know of an address: the port only if it is unusual. */
const shortAddress = (address) => address.replace(new RegExp(`:${DEFAULT_PORT}$`), '');

/** `[state, reason, text, title]`, the title only while sending. */
function message() {
  if (phonesFailed) return ['error', 'storage', t('errorStorage')];
  if (settingsOpen || (pairingAnother && phones.length)) return ['', '', ''];
  if (!pass) return notice ?? ['', '', phones.length ? t('homeText') : t('setupText')];
  if (pass.stage === 'opening') return ['opening', '', t('opening')];
  if (pass.stage === 'ask') return ['ask', '', t('askText', pass.host)];
  if (pass.stage === 'problem') {
    const { reason } = pass;
    if (reason === 'too_large') return ['problem', reason, t('problemTooLarge')];
    if (reason === 'broken') return ['problem', reason, t('problemBroken')];
    if (pass.chosen || pass.bytes) return ['problem', reason, reason === 'not_zip' ? t('problemNotPass') : t('problemUnreadable')];
    if (pass.download === undefined) return ['problem', reason, t('problemLink')];
    if (opensDirectly && originPattern(pass.url)) return ['problem', reason, t('problemAgain')];
    if (access.files && reason === 'not_zip') return ['problem', reason, t('problemNotPass')];
    return ['problem', reason, t('problemOnce')];
  }
  if (!phones.length) return ['ready', '', t('readyNoPhone')];
  const { state, reason } = transfer;
  const { name } = phone();
  const texts = {
    idle: () => [''],
    sending: () => ['', t('sending')],
    waiting: () => (reason === 'busy' ? [t('busyText'), t('busyTitle', name)] : [t('waitingText'), t('waitingTitle', name)]),
    sent: () => [t('sentText', name), t('sentTitle')],
    error: () => [({
      unrecognized: () => t('errorUnrecognized'),
      too_large: () => t('problemTooLarge'),
      unsupported: () => t('errorUnsupported'),
    }[reason] ?? (() => t('errorProtocol')))(), t('errorTitle')],
  };
  return [state === 'idle' ? 'ready' : state, reason, ...texts[state]()];
}

/** In Firefox a pass opens in the tab of the website. Closing that would lose the website. */
const cameFromSite = () => history.length > 1;

function linkTitle({ host }) {
  if (/(^|\.)pay\.google\.com$/.test(host)) return t('linkFrom', 'Google Wallet');
  if (/(^|\.)samsung\.com$/.test(host)) return t('linkFrom', 'Samsung Wallet');
  if (/(^|\.)huawei\.com$/.test(host)) return t('linkFrom', 'Huawei Wallet');
  return t('linkTitle');
}

/** Setting the same text again would make screen readers repeat it. */
function show(element, [state, reason, text]) {
  element.dataset.state = state;
  element.dataset.reason = reason;
  if (element.textContent !== text) element.textContent = text;
}

function showMessage([state, reason, text, title = '']) {
  Object.assign($('message').dataset, { state, reason });
  if ($('message-title').textContent !== title) $('message-title').textContent = title;
  if ($('message-text').textContent !== text) $('message-text').textContent = text;
  $('message').hidden = !text && !title;
}

// ------------------------------------------------------------------------------------------- rendering

function render() {
  const focused = document.activeElement;
  const pairView = !phonesFailed && (phones.length === 0 || pairingAnother);
  const stage = pass?.stage;
  const state = transfer?.state;
  const passView = pass !== null && !settingsOpen && !(pairingAnother && phones.length);

  $('heading').textContent = settingsOpen && !pairView ? t('settings')
    : passView ? '' : pairView ? t('setupHeading') : t('homeHeading');
  $('heading').hidden = $('heading').textContent === '';
  $('settings-open').hidden = settingsOpen || pairView;
  $('settings-close').hidden = !(settingsOpen || (pairingAnother && phones.length));

  // Like in a PDF viewer, page and tab are named after the file.
  const name = passView ? pass.filename ?? (pass.text ? linkTitle(pass) : t('unnamedPass')) : 'PassCatcher';
  $('name').textContent = $('name').title = name;
  document.title = passView ? `${name} – PassCatcher` : name;

  $('card').hidden = !passView;
  if (passView) renderCard();
  $('details').hidden = !passView || !$('details-list').childElementCount;
  showMessage(message());

  $('pass').hidden = !passView;
  const ready = stage === 'ready' && phones.length > 0;
  const choosing = ready && phones.length > 1 && (state === 'idle' || state === 'error');
  $('scene').hidden = !(passView && ready && state !== 'idle' && !phonesFailed);
  $('scene').dataset.state = state ?? '';
  $('phone-row').hidden = !choosing;
  if (choosing) renderPhoneChoice();
  $('allow').hidden = stage !== 'ask';
  $('allow-all').hidden = stage !== 'ask' || !opensDirectly; // Chromium has something better, see renderAccess().
  $('allow').textContent = pass?.host ? t('allowSite', pass.host) : '';
  $('send').hidden = !(ready && state === 'idle');
  $('send').textContent = ready ? t('sendTo', phone().name) : '';
  $('retry').hidden = !(ready && transfer.reason === 'protocol'); // Nothing else would go better the second time.
  $('reconnect').hidden = !(ready && transfer.reason === 'unrecognized');
  $('close').hidden = !(ready && state === 'sent');
  $('close').textContent = cameFromSite() ? t('backToSite') : t('closeTab');
  $('again').hidden = !(ready && state === 'sent');
  $('stop').hidden = !(ready && transfer.busy);
  $('choose').hidden = !(stage === 'problem' || stage === 'ask');
  // The address is only interesting when the phone does not answer.
  const helps = ready && ((state === 'waiting' && transfer.reason === 'unreachable') || transfer.reason === 'protocol');
  $('help').hidden = !helps;
  $('help').ariaExpanded = String(addressOpen);
  $('address-form').hidden = !(helps && addressOpen);
  const { dataset } = $('address');
  if (phone() && (dataset.phone !== phone().id || dataset.saved !== phone().address)) {
    $('address').value = shortAddress(phone().address);
    Object.assign(dataset, { phone: phone().id, saved: phone().address });
    markAddress(true);
  }

  $('home').hidden = pass !== null || settingsOpen || pairView;
  // A pass comes first. The phone is needed once it has opened.
  $('pair-form').hidden = !pairView || (passView && stage !== 'ready');
  $('pair').disabled = pairing.state === 'pairing';
  show($('pair-status'), [pairing.state, pairing.reason ?? '', pairing.text ?? '']);
  $('phones').hidden = !settingsOpen || pairView;
  if (!$('phones').hidden) renderPhones();
  renderAccess(settingsOpen, pairView, stage);

  // Keyboard users would otherwise be sent back to the top of the page when their button goes away.
  if (focused && focused !== document.body && !focused.getClientRects().length) {
    ($('heading').hidden ? $('card') : $('heading')).focus();
  }
}

function renderCard() {
  const { summary } = pass;
  const date = summary?.date?.toLocaleString(document.documentElement.lang, { dateStyle: 'medium', timeStyle: 'short' });
  const more = summary?.count > 1 ? t('morePasses', summary.count) : null;
  $('card-issuer').textContent = summary?.issuer ?? '';
  $('card-title').textContent = summary?.title ?? (pass.text ? linkTitle(pass) : pass.filename ?? t('unnamedPass'));
  $('card-detail').textContent = [more, date, pass.host && t('fromSite', pass.host)].filter(Boolean).join(' · ');
  $('card').style.setProperty('--pass', summary?.colour ?? '');
  $('card').dataset.tone = summary?.colour ? (isDark(summary.colour) ? 'dark' : 'light') : '';
  $('card-logo').hidden = !pass.logo;
  if (pass.logo && $('card-logo').src !== pass.logo) $('card-logo').src = pass.logo;
  if (rendered !== (summary ?? pass)) renderContent(summary);
}

/** What the lower part of the card and the details were made from. They stay as they are until there is another pass. */
let rendered = null;

function renderContent(summary) {
  rendered = summary ?? pass;
  const entry = ({ label, value }) => {
    const row = document.createElement('div');
    row.classList.toggle('long', value.length > 40 || !label);
    if (label) row.append(Object.assign(document.createElement('dt'), { textContent: label }));
    row.append(Object.assign(document.createElement('dd'), { textContent: value }));
    return row;
  };
  const { fields = [], details = [], expires, code } = summary ?? {};
  $('card-fields').replaceChildren(...fields.map(entry));
  $('card-fields').hidden = !fields.length;
  const until = expires?.toLocaleString(document.documentElement.lang, { dateStyle: 'medium', timeStyle: 'short' });
  $('details-list').replaceChildren(...[...(until ? [{ label: t('validUntil'), value: until }] : []), ...details].map(entry));
  $('details').open = false;

  $('barcode').hidden = !code?.rows;
  $('barcode-note').hidden = !code || Boolean(code.rows);
  $('barcode-note').textContent = !code || code.rows ? '' : code.name ? t('codeNotShown', code.name) : t('codeUnknown');
  $('barcode-fake').replaceChildren(...(code?.rows ? [drawing(madeUp(code), code.linear)] : []));
  if (code?.rows) $('barcode').style.height = `${codeSize(code.rows, code.linear).height + 84}px`;
  showCode(false);
}

// ---- The code ----

/** Whole pixels per module, or scanners have a hard time. */
function codeSize(rows, linear) {
  const width = rows[0].length;
  if (linear) return { width: width * (width > 200 ? 1 : 2), height: 110 };
  const side = width * Math.max(3, Math.floor(176 / width));
  return { width: side, height: side };
}

function drawing(rows, linear) {
  const svg = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
  const path = document.createElementNS('http://www.w3.org/2000/svg', 'path');
  const { width, height } = codeSize(rows, linear);
  const attributes = {
    viewBox: `0 0 ${rows[0].length} ${rows.length}`, width, height, 'shape-rendering': 'crispEdges', preserveAspectRatio: linear ? 'none' : 'xMidYMid',
  };
  for (const [name, value] of Object.entries(attributes)) svg.setAttribute(name, value);
  path.setAttribute('d', rows.flatMap((row, y) => row.map((dark, x) => (dark ? `M${x} ${y}h1v1h-1z` : ''))).join(''));
  svg.append(path);
  return svg;
}

/** Looks like the code of the pass from afar, but has nothing to do with it. */
function madeUp({ rows, linear }) {
  const size = rows[0].length;
  if (linear) {
    const bars = [];
    while (bars.length < size) bars.push(...Array(1 + Math.floor(Math.random() * 3)).fill(bars.at(-1) !== true));
    return [bars.slice(0, size)];
  }
  const corner = (x, y) => [[0, 0], [size - 7, 0], [0, size - 7]].map(([left, top]) => [x - left, y - top])
    .find(([a, b]) => a >= 0 && a < 7 && b >= 0 && b < 7);
  return rows.map((row, y) => row.map((_, x) => {
    const inside = corner(x, y);
    if (!inside) return Math.random() < 0.5;
    const distance = Math.max(Math.abs(inside[0] - 3), Math.abs(inside[1] - 3));
    return distance !== 2;
  }));
}

/** The real code is only in the page while it is shown. */
function showCode(shown) {
  const code = pass?.summary?.code;
  const on = shown && Boolean(code?.rows);
  $('barcode-real').replaceChildren(...(on ? [drawing(code.rows, code.linear)] : []));
  if (on && code.caption) $('barcode-real').append(Object.assign(document.createElement('span'), { textContent: code.caption }));
  $('barcode').toggleAttribute('data-shown', on);
  $('barcode').ariaLabel = on ? t('hideCode') : t('showCode');
}
$('barcode').addEventListener('click', () => showCode(!$('barcode').hasAttribute('data-shown')));

function renderPhoneChoice() {
  const box = $('phone');
  const options = phones.map(({ id, name }) => new Option(name, id, false, id === phone().id));
  const same = box.options.length === options.length
    && options.every((option, i) => option.value === box.options[i].value && option.text === box.options[i].text);
  if (!same) box.replaceChildren(...options);
  box.value = phone().id;
}

/** What saves the user from being asked for each pass. Also shown on the start page until it is done. */
function renderAccess(inSettings, pairView, stage) {
  const done = opensDirectly ? access.allSites : access.files;
  const helps = !opensDirectly && (stage === 'ask' || (stage === 'problem' && pass.download !== undefined && pass.reason !== 'too_large'));
  $('access').hidden = pairView ? !helps : !(inSettings || (!done && (!pass || helps)));
  $('access-text').textContent = opensDirectly
    ? (done ? t('accessSitesOn') : t('accessSitesOff'))
    : (done ? t('accessFilesOn') : t('accessFilesOff'));
  $('access-sites').hidden = !opensDirectly || done;
  $('access-files').hidden = opensDirectly || done;
}

function renderPhones() {
  const list = $('phone-list');
  const shape = JSON.stringify(phones.map(({ id, name, address }) => [id, name, address]));
  if (list.dataset.shape === shape) return;
  list.dataset.shape = shape;
  list.replaceChildren(...phones.map((entry) => {
    const item = document.createElement('li');
    const text = document.createElement('div');
    text.append(Object.assign(document.createElement('strong'), { textContent: entry.name }),
      Object.assign(document.createElement('span'), { className: 'muted', textContent: shortAddress(entry.address) }));
    // Removing takes two clicks, so that one slip does not lose a phone.
    const remove = Object.assign(document.createElement('button'), { type: 'button', textContent: t('remove') });
    let armed = false;
    const arm = (value) => {
      armed = value;
      remove.textContent = value ? t('removeConfirm') : t('remove');
      remove.classList.toggle('danger', value);
    };
    remove.addEventListener('blur', () => arm(false));
    remove.addEventListener('click', () => (armed ? changePhones(() => keeper.remove(entry.id)) : arm(true)));
    item.append(text, remove);
    return item;
  }));
}

// ---------------------------------------------------------------------------------------------- sending

const content = () => (pass.text ? { text: pass.text } : { bytes: pass.bytes, filename: pass.filename });

$('allow').addEventListener('click', () => allow([originPattern(pass.url)]));
$('allow-all').addEventListener('click', () => allow(ALL_SITES));
$('access-sites').addEventListener('click', () => allow(ALL_SITES));
$('send').addEventListener('click', () => transfer.start(content(), phone()));
$('again').addEventListener('click', () => transfer.start(content(), phone()));
$('retry').addEventListener('click', () => transfer.resume(content(), phone()));
$('close').addEventListener('click', () => {
  if (cameFromSite()) history.back();
  else api.tabs.remove(tabId);
});
$('stop').addEventListener('click', () => transfer.stop());
document.addEventListener('visibilitychange', () => {
  if (document.hidden) showCode(false);
  else transfer?.wake();
});
$('phone').addEventListener('change', () => {
  phoneId = $('phone').value;
  transfer.stop(); // What went wrong was about the other phone.
  render();
});

function markAddress(valid) {
  $('address').setAttribute('aria-invalid', String(!valid));
  $('address-error').hidden = valid;
}
$('help').addEventListener('click', () => {
  addressOpen = !addressOpen;
  render();
  if (addressOpen) $('address').focus();
});
$('address-form').addEventListener('submit', async (event) => {
  event.preventDefault();
  const of = pass;
  const address = parseAddress($('address').value);
  markAddress(address !== null);
  if (!address) return;
  addressOpen = false;
  if (address !== phone().address) await changePhones(() => keeper.updateAddress(phone().id, address));
  else render();
  // Meanwhile another pass may have opened. The user has not sent that one.
  if (pass === of && pass?.stage === 'ready' && transfer.state !== 'sent') transfer.resume(content(), phone());
});

// Only the user can change this, on the browser's page about the extension. The extension then starts again.
$('access-files').addEventListener('click', async () => {
  await api.storage.local.set({ switching: true });
  await api.tabs.create({ url: `chrome://extensions/?id=${api.runtime.id}` });
});

// ---------------------------------------------------------------------------------------------- files

async function takeFile(file) {
  if (!file) return;
  const filename = baseName(file.name);
  let problem = file.size > MAX_ARCHIVE_BYTES ? 'too_large' : null;
  const bytes = problem ? null : await file.arrayBuffer().then((buffer) => new Uint8Array(buffer), () => null);
  if (!problem && !bytes) problem = 'unreadable';
  if (!problem && !looksLikeZip(bytes)) problem = 'not_zip';
  if (!problem) {
    // The file is the download that could not be opened, or any other once a pass is open.
    open({ kind: 'file', filename, bytes, host: pass?.download === undefined || pass.stage === 'ready' ? null : pass.host });
  } else if (pass && pass.stage !== 'ready') {
    pass.chosen = true;
    setStage(pass, 'problem', problem);
  } else {
    open({ kind: 'file', filename, chosen: true });
    setStage(pass, 'problem', problem);
  }
}

for (const button of document.querySelectorAll('.choose')) button.addEventListener('click', () => $('file').click());
$('file').addEventListener('change', async () => {
  await takeFile($('file').files[0]);
  $('file').value = ''; // So that choosing the same file again is noticed.
});

const carriesFile = (event) => event.dataTransfer?.types.includes('Files');
document.addEventListener('dragover', (event) => {
  if (!carriesFile(event)) return;
  event.preventDefault();
  document.body.classList.add('dragging');
});
document.addEventListener('dragleave', (event) => {
  if (!event.relatedTarget) document.body.classList.remove('dragging');
});
document.addEventListener('drop', (event) => {
  if (!carriesFile(event)) return;
  event.preventDefault(); // Otherwise the browser would open the file.
  document.body.classList.remove('dragging');
  takeFile(event.dataTransfer.files[0]);
});

// --------------------------------------------------------------------------------------------- phones

async function loadPhones() {
  try {
    phones = await keeper.list();
    phonesFailed = false;
  } catch {
    phonesFailed = true;
  }
}

async function changePhones(work) {
  await work().catch(() => { phonesFailed = true; });
  const before = phone();
  await loadPhones();
  // What was on its way must not go to another phone by itself.
  if (before && !phones.some(({ id }) => id === before.id)) transfer?.stop();
  render();
}

function startPairing() {
  pairingAnother = true;
  settingsOpen = false;
  pairing = { state: '' };
  render();
  $('pair-address').focus();
}
$('pair-another').addEventListener('click', startPairing);
$('reconnect').addEventListener('click', startPairing);
$('settings-open').addEventListener('click', () => {
  settingsOpen = true;
  render();
});
$('settings-close').addEventListener('click', () => {
  settingsOpen = pairingAnother = false;
  pairing = { state: '' };
  render();
});

const PAIRING_ERRORS = {
  unreachable: () => t('pairUnreachable'),
  unrecognized: () => t('pairUnrecognized'),
  busy: () => t('pairBusy'),
  full: () => t('pairFull'),
  storage: () => t('errorStorage'),
};

function failPairing(reason, text) {
  pairing = { state: 'error', reason, text };
  render();
}

$('pair-form').addEventListener('submit', async (event) => {
  event.preventDefault();
  if (pairing.state === 'pairing') return;
  const address = parseAddress($('pair-address').value);
  const code = normalizeCode($('code').value);
  $('pair-address').setAttribute('aria-invalid', String(!address));
  $('code').setAttribute('aria-invalid', String(address !== null && !code));
  if (!address) {
    $('pair-address').focus();
    failPairing('invalid_address', t('errorAddress'));
    return;
  }
  if (!code) {
    $('code').focus();
    failPairing('invalid_code', t('errorCode'));
    return;
  }
  pairing = { state: 'pairing', text: t('pairWorking') };
  render();
  const { browser, system } = browserAndSystem(navigator);
  const browserName = truncateUtf8(system ? t('defaultBrowserName', browser, system) : browser, NAME_BYTES);
  try {
    const { id, name } = await keeper.connect({ address, code, browserName, defaultName: t('defaultPhoneName') });
    phoneId = id;
    pairing = { state: '' };
    pairingAnother = false;
    $('code').value = $('pair-address').value = '';
    transfer?.stop();
    if (!pass) notice = ['paired', '', t('pairDone', name)];
    await loadPhones();
    render();
  } catch (error) {
    const reason = error instanceof CompanionError ? error.reason : 'storage';
    failPairing(reason, (PAIRING_ERRORS[reason] ?? (() => t('pairProtocol')))());
  }
});
$('code').addEventListener('input', () => {
  const code = $('code');
  const formatted = formatCode(code.value, code.selectionStart ?? code.value.length);
  if (formatted.value === code.value) return;
  code.value = formatted.value;
  code.setSelectionRange(formatted.caret, formatted.caret);
});

// ---------------------------------------------------------------------------------------------- start

const { id: tabId, incognito: isPrivate } = await api.tabs.getCurrent();
let loaded = false;
api.runtime.onMessage.addListener((request, sender, answer) => {
  // There is one viewer, and one for private windows. The newest one stays.
  if (request.do === 'ready' && sender.tab.incognito === isPrivate && request.since > performance.timeOrigin) api.tabs.remove(tabId);
  if (!loaded || request.isPrivate !== isPrivate) return; // The background then waits for this page to ask, see below.
  if (request.do === 'show' || request.do === 'focus') answer({ tabId });
  if (request.do === 'show') open(request.pass);
});
api.permissions.onAdded.addListener(accessChanged);
api.permissions.onRemoved.addListener(accessChanged);

localize();
await Promise.all([loadPhones(), loadAccess()]);
loaded = true;
const waiting = await api.runtime.sendMessage({ do: 'ready', since: performance.timeOrigin }).catch(() => null);
// A newer one may have come before this answer.
if (waiting?.pass && !(pass?.id >= waiting.pass.id)) open(waiting.pass);
render();
