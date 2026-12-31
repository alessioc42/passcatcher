// The popup. It only shows what background.js reports and passes on what the user does, so it can close at
// any time. Opened as a tab with "?file=<item>", it also takes files: a file dialog would close the popup.

import { api } from './lib/api.js';
import { baseName, looksLikeZip } from './lib/detect.js';
import { browserAndSystem, formatCode, truncateUtf8 } from './lib/format.js';
import { originPattern, typedHandoff } from './lib/handoff.js';
import { localize, t } from './lib/i18n.js';
import { MAX_ARCHIVE_BYTES, normalizeCode, parseAddress } from './lib/protocol.js';

const NAME_BYTES = 64;
const $ = (id) => document.getElementById(id);

const fileFor = new URLSearchParams(location.search).get('file');
const isTab = fileFor !== null;

/** Null while the background is not connected. */
let port = null;
let unsent = [];
let state = null;
/** The item on screen. Null means the form for something new. */
let selectedId = null;
let known = new Set();
/** The user asked for the empty form. */
let composing = false;
let phonesView = false;
/** Whether the pairing form is shown below the phones. Without a phone it always is. */
let pairingAnother = false;
/** What is wrong with a chosen file: `too_large`, `not_zip` or `unreadable`. */
let fileProblem = null;
/** What look() returned when the page was last drawn. */
let shown = null;
let phoneIdForLink = null;

function tell(what, more = {}) {
  const message = { do: what, ...more };
  unsent.push(message);
  flush();
}

/** Keeps what cannot be sent until the background is back. */
function flush() {
  try {
    while (port && unsent.length) {
      port.postMessage(unsent[0]);
      unsent.shift();
    }
  } catch {
    // Disconnected. connect() tries again.
  }
}

function connect() {
  port = api.runtime.connect({ name: isTab ? 'tab' : 'popup' });
  port.onMessage.addListener((next) => {
    takeState(next);
    render();
  });
  // The background may have been restarted.
  port.onDisconnect.addListener(() => {
    port = null;
    setTimeout(connect, 200);
  });
  flush();
}

function takeState(next) {
  const first = state === null;
  const wasPairing = state?.pairing.state === 'pairing';
  state = next;
  const ids = next.items.map((item) => item.id);
  const fresh = ids.some((id) => !known.has(id));
  known = new Set(ids);
  if (next.select) selectedId = next.select;
  else if (first && fileFor) selectedId = Number(fileFor);
  // What the user is looking at never changes by itself. The tab only shows what it was opened for or has added.
  if (!ids.includes(selectedId)) {
    const typing = $('link').value !== '' || (composing && !fresh);
    selectedId = isTab || typing ? null : ids.at(-1) ?? null;
  }
  if (selectedId !== null) composing = false;
  if (look() !== shown) fileProblem = null; // It was about what is no longer on screen.
  if (wasPairing && next.pairing.state === 'paired') {
    phonesView = pairingAnother = false;
    $('code').value = '';
    $('pair-address').value = '';
  }
}

const selected = () => state.items.find((item) => item.id === selectedId);
const look = () => JSON.stringify([selectedId, selected()?.state, selected()?.reason]);
const noPhone = () => state.phonesLoaded && state.phones.length === 0;

// ---------------------------------------------------------------------------------------------- texts

function sendStatus(item) {
  if (state.storageFailed) return ['error', 'storage', t('errorStorage')];
  if (fileProblem) {
    return ['pick', fileProblem, {
      too_large: () => t('pickTooLarge'), not_zip: () => t('pickNotPass'), unreadable: () => t('pickUnreadable'),
    }[fileProblem]()];
  }
  if (!item && !composing) {
    if (state.pairing.state === 'paired') return ['paired', '', t('pairDone', state.pairing.name)];
    if (state.notice === 'expired') return ['idle', 'expired', t('statusExpired')];
    if (state.notice === 'lost') return ['idle', 'lost', t('statusLost')];
  }
  if (!item) return ['idle', '', t('statusChoose')];
  const phone = state.phones.find(({ id }) => id === item.phoneId)?.name ?? '';
  const { reason } = item;
  const texts = {
    idle: () => (reason === 'cancelled' ? t('statusCancelled') : item.origin ? t('statusReadyFetch') : t('statusReady')),
    asking: () => t('statusAsking', item.host),
    fetching: () => t('statusFetching'),
    sending: () => t('statusSending', phone),
    waiting: () => (reason === 'busy' ? t('statusWaitingBusy') : t('statusWaiting')),
    sent: () => t('statusSent'),
    pick: () => ({
      denied: () => t('pickDenied'),
      too_large: () => t('pickTooLarge'),
      not_zip: () => t('pickNotPassFetched'),
      fetch: () => t('pickFetchFailed'),
    }[reason] ?? (() => (item.downloaded ? t('pickDownloaded') : t('pickLink'))))(),
    error: () => ({
      unrecognized: () => t('errorUnrecognized'),
      too_large: () => t('errorTooLarge'),
      unsupported: () => t('errorUnsupported'),
    }[reason] ?? (() => t('errorProtocol')))(),
  };
  return [item.state, reason, texts[item.state]()];
}

function pairStatus() {
  const { state: current, reason } = state.pairing;
  if (current === 'pairing') return ['pairing', '', t('pairWorking')];
  if (current !== 'error') return ['', '', ''];
  const texts = {
    unreachable: () => t('pairUnreachable'),
    unrecognized: () => t('pairUnrecognized'),
    busy: () => t('pairBusy'),
    full: () => t('pairFull'),
    storage: () => t('errorStorage'),
  };
  return ['error', reason, (texts[reason] ?? (() => t('pairProtocol')))()];
}

/** Setting the same text again would make screen readers repeat it. */
function show(element, [name, reason, text]) {
  element.dataset.state = name;
  element.dataset.reason = reason;
  if (element.textContent !== text) element.textContent = text;
}

// ------------------------------------------------------------------------------------------- rendering

function choice(group, value, title, detail, checked) {
  const label = document.createElement('label');
  label.className = 'choice';
  const radio = Object.assign(document.createElement('input'), { type: 'radio', name: group, value, checked });
  const text = document.createElement('span');
  text.append(Object.assign(document.createElement('span'), { className: 'choice-name', textContent: title }),
    Object.assign(document.createElement('span'), { className: 'muted', textContent: detail }));
  label.append(radio, text);
  return label;
}

/** Replaces the choices only if they differ, so that the keyboard focus stays where it is. */
function renderChoices(box, labels) {
  const old = [...box.querySelectorAll('label')];
  const same = old.length === labels.length && old.every((label, i) => label.isEqualNode(labels[i])
    && label.firstChild.checked === labels[i].firstChild.checked);
  if (same) return;
  const focused = old.some((label) => label.contains(document.activeElement));
  old.forEach((label) => label.remove());
  box.append(...labels);
  if (focused) box.querySelector('input:checked')?.focus();
}

const nameOf = (item) => (item.kind === 'text' ? t('linkLabel') : item.filename || t('unnamedPass'));

function shortStatus(item) {
  if (item.state === 'sent') return t('shortSent');
  if (item.state === 'pick' || item.state === 'error') return t('shortProblem');
  if (item.state === 'waiting') return t('shortWaiting');
  return item.host ?? '';
}

function render() {
  const focused = document.activeElement;
  shown = look();
  const pairView = phonesView || noPhone();
  $('send-view').hidden = pairView;
  $('phones-view').hidden = !pairView;
  $('back').hidden = !phonesView || noPhone();
  $('manage').hidden = pairView || !state.phonesLoaded;
  $('heading').textContent = !pairView ? t('heading') : noPhone() ? t('pairHeading') : t('managePhones');
  if (pairView) renderPhonesView();
  else renderSendView();
  // Keyboard users would otherwise be sent back to the top of the page when their button goes away.
  if (focused && !focused.getClientRects().length) $('heading').focus();
}

/** The phone that Send would use. */
const shownPhone = (item) => state.phones.find(({ id }) => id === (item ? item.phoneId : phoneIdForLink))
  ?? (item ? undefined : state.phones.at(-1));

function renderSendView() {
  const item = selected();
  const busy = item !== undefined && ['asking', 'fetching', 'sending', 'waiting'].includes(item.state);
  const { state: current, reason } = item ?? { state: 'new' };

  $('items').hidden = state.items.length < 2 || !item;
  renderChoices($('items'), state.items.map((entry) => choice('item', entry.id, nameOf(entry), shortStatus(entry), entry.id === selectedId)));

  $('item').hidden = !item || !$('items').hidden; // The list already names it.
  $('item-name').textContent = item ? nameOf(item) : '';
  $('item-detail').textContent = item?.host ? t('fromSite', item.host) : '';
  show($('status'), sendStatus(item));

  $('link-row').hidden = item !== undefined;
  // Asking counts as well: the user may have said no while the popup was closed.
  $('source').hidden = !isTab || (busy && current !== 'asking');
  $('choose').hidden = isTab || !(item === undefined || current === 'pick' || current === 'asking');

  const phone = shownPhone(item);
  $('phones').hidden = state.phones.length < 2 || current === 'sent';
  renderChoices($('phones'), state.phones.map((entry) => choice('phone', entry.id, entry.name, entry.address, entry.id === phone?.id)));
  $('phones').disabled = current === 'sending';
  $('target').hidden = state.phones.length !== 1 || current === 'sent' || current === 'waiting';
  $('target').textContent = phone ? t('sendsTo', phone.name) : '';

  // The address is only interesting when the phone does not answer as expected.
  $('address-row').hidden = !phone || !(current === 'waiting' || (current === 'error' && reason !== 'too_large' && reason !== 'unsupported'));
  $('address-label').textContent = phone ? t('addressOf', phone.name) : '';
  // Something mistyped stays, with its error, until the user corrects it.
  const { dataset } = $('address');
  if (phone && (dataset.phone !== phone.id || dataset.saved !== phone.address)) {
    $('address').value = phone.address;
    dataset.phone = phone.id;
    dataset.saved = phone.address;
    markAddress(true);
  }

  const sendable = item ? item.ready || item.origin !== null : $('link').value.trim() !== '';
  $('send').hidden = !(!item || (current === 'idle' || current === 'asking' || (current === 'pick' && sendable)));
  $('send').disabled = !sendable || !phone;
  $('retry').hidden = !(current === 'error' && (reason === 'unrecognized' || reason === 'protocol'));
  $('again').hidden = current !== 'sent';
  $('cancel').hidden = !busy;
  $('remove').hidden = !item;
  $('other').hidden = !item || isTab;
  $('file-hint').hidden = !(state.fileAccess === 'off' && item?.downloaded && current === 'pick');
}

function renderPhonesView() {
  $('phones-error').hidden = !state.storageFailed;
  show($('pair-status'), problem ? ['error', problem.reason, problem.text] : pairStatus());
  $('pair').disabled = state.pairing.state === 'pairing';
  $('pair-form').hidden = !(noPhone() || pairingAnother);
  $('pair-another').hidden = !$('pair-form').hidden;
  $('file-settings').hidden = state.fileAccess !== 'off' || !$('pair-form').hidden;
  const list = $('phone-list');
  list.hidden = state.phones.length === 0 || pairingAnother;
  const shape = JSON.stringify(state.phones);
  // Not while something in the list is being edited.
  if (list.dataset.shape === shape) return;
  list.dataset.shape = shape;
  list.replaceChildren(...state.phones.map(phoneEntry));
}

// ---------------------------------------------------------------------------------------------- sending

$('send').addEventListener('click', () => {
  const item = selected();
  const origin = item ? item.origin : originPattern(typedHandoff($('link').value).url);
  // Nothing may be awaited before this: browsers only ask while the click is being handled. The answer also
  // reaches the background, because the browser's question may close the popup.
  const answer = origin ? api.permissions.request({ origins: [origin] }) : null;
  const phoneId = shownPhone(item).id;
  fileProblem = null;
  if (item) {
    tell('start', { id: item.id, phoneId });
  } else {
    tell('link', { text: $('link').value, phoneId });
    $('link').value = '';
  }
  answer?.then((granted) => {
    if (granted) tell('granted');
    else tell('denied', { origin });
  }, () => tell('denied', { origin }));
});
for (const name of ['cancel', 'retry', 'again', 'remove']) {
  $(name).addEventListener('click', () => {
    fileProblem = null;
    tell(name, { id: selectedId });
    render();
  });
}
$('link').addEventListener('input', render);
$('link').addEventListener('keydown', (event) => {
  if (event.key === 'Enter' && !$('send').disabled) $('send').click();
});
$('other').addEventListener('click', () => {
  composing = true;
  selectedId = null;
  render();
  $('link').focus();
});
$('items').addEventListener('change', (event) => {
  selectedId = Number(event.target.value);
  fileProblem = null;
  render();
});
$('phones').addEventListener('change', (event) => {
  if (selected()) {
    tell('choosePhone', { id: selectedId, phoneId: event.target.value });
  } else {
    phoneIdForLink = event.target.value;
    render();
  }
});

function markAddress(valid) {
  $('address').setAttribute('aria-invalid', String(!valid));
  $('address-error').hidden = valid;
}
$('address').addEventListener('change', () => {
  const address = parseAddress($('address').value);
  markAddress(address !== null);
  if (address) tell('address', { phoneId: $('address').dataset.phone, address });
});
$('address').addEventListener('keydown', (event) => {
  if (event.key === 'Enter') $('address').blur();
});

// ---------------------------------------------------------------------------------------------- files

$('choose').addEventListener('click', async () => {
  await api.tabs.create({ url: api.runtime.getURL(`popup.html?file=${selectedId ?? ''}`) });
  window.close();
});

// Only the user can change this, on the browser's page about the extension.
for (const id of ['file-access', 'file-settings']) {
  $(id).addEventListener('click', async () => {
    await api.tabs.create({ url: `chrome://extensions/?id=${api.runtime.id}` });
    window.close();
  });
}

async function takeFile(file) {
  if (!file || !isTab) return;
  const id = selectedId; // It may change while the file is read.
  fileProblem = null;
  if (file.size > MAX_ARCHIVE_BYTES) {
    fileProblem = 'too_large';
  } else {
    try {
      const header = new Uint8Array(await file.slice(0, 4).arrayBuffer());
      if (looksLikeZip(header)) tell('file', { id, filename: baseName(file.name), data: await base64(file) });
      else fileProblem = 'not_zip';
    } catch {
      fileProblem = 'unreadable';
    }
  }
  render();
}

const base64 = (file) => new Promise((resolve, reject) => {
  const reader = new FileReader();
  reader.onload = () => resolve(reader.result.slice(reader.result.indexOf(',') + 1));
  reader.onerror = () => reject(reader.error);
  reader.readAsDataURL(file);
});

$('file').addEventListener('change', () => {
  takeFile($('file').files[0]).finally(() => {
    $('file').value = ''; // So that choosing the same file again is noticed.
  });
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
  if (!$('source').hidden) takeFile(event.dataTransfer.files[0]);
});

// --------------------------------------------------------------------------------------------- phones

/** A mistake in the pairing form, found before asking the phone. */
let problem = null;

$('manage').addEventListener('click', () => {
  phonesView = true;
  render();
});
$('back').addEventListener('click', () => {
  if (pairingAnother) pairingAnother = false;
  else phonesView = false;
  problem = null;
  tell('forgetPairing');
  render();
});

$('pair-another').addEventListener('click', () => {
  pairingAnother = true;
  render();
  $('pair-address').focus();
});

$('pair-form').addEventListener('submit', (event) => {
  event.preventDefault();
  if ($('pair').disabled) return;
  const address = parseAddress($('pair-address').value);
  const code = normalizeCode($('code').value);
  const name = truncateUtf8($('browser-name').value.trim(), NAME_BYTES);
  const wrong = !address ? ['pair-address', 'invalid_address', t('errorAddress')]
    : !code ? ['code', 'invalid_code', t('errorCode')]
      : !name ? ['browser-name', 'invalid_name', t('errorName')] : null;
  for (const id of ['pair-address', 'code', 'browser-name']) $(id).setAttribute('aria-invalid', String(wrong?.[0] === id));
  problem = wrong && { reason: wrong[1], text: wrong[2] };
  if (wrong) $(wrong[0]).focus();
  else tell('pair', { address, code, name });
  render();
});
$('code').addEventListener('input', () => {
  const code = $('code');
  const formatted = formatCode(code.value, code.selectionStart ?? code.value.length);
  if (formatted.value === code.value) return;
  code.value = formatted.value;
  code.setSelectionRange(formatted.caret, formatted.caret);
});
// The popup closes when the user looks something up elsewhere. The address need not be typed again then.
$('pair-address').addEventListener('input', () => api.storage.session.set({ draft: $('pair-address').value.slice(0, 40) }));

function field(id, label, value, onChange) {
  const box = Object.assign(document.createElement('div'), { className: 'field' });
  const input = Object.assign(document.createElement('input'), { id, type: 'text', value, autocomplete: 'off', spellcheck: false });
  input.addEventListener('change', () => onChange(input));
  box.append(Object.assign(document.createElement('label'), { htmlFor: id, textContent: label }), input);
  return box;
}

function phoneEntry(phone) {
  const entry = document.createElement('li');
  const name = field(`name-${phone.id}`, t('phoneNameLabel'), phone.name, (input) => {
    const next = truncateUtf8(input.value.trim(), NAME_BYTES);
    if (next) tell('rename', { phoneId: phone.id, name: next });
    else input.value = phone.name;
  });
  const wrong = Object.assign(document.createElement('p'), {
    id: `address-error-${phone.id}`, className: 'field-error', role: 'alert', textContent: t('errorAddress'), hidden: true,
  });
  const address = field(`address-${phone.id}`, t('pairAddressLabel'), phone.address, (input) => {
    const next = parseAddress(input.value);
    input.setAttribute('aria-invalid', String(!next));
    wrong.hidden = next !== null;
    if (next) tell('address', { phoneId: phone.id, address: next });
  });
  address.querySelector('input').setAttribute('aria-describedby', wrong.id);
  address.append(wrong);
  const since = Object.assign(document.createElement('p'), {
    className: 'muted', textContent: t('phoneSince', new Date(phone.createdAt).toLocaleDateString()),
  });
  // Removing takes two clicks, so that one slip does not lose a pairing.
  const remove = Object.assign(document.createElement('button'), { type: 'button', textContent: t('remove') });
  let armed = false;
  const arm = (value) => {
    armed = value;
    remove.textContent = value ? t('removeConfirm') : t('remove');
    remove.classList.toggle('danger', value);
  };
  remove.addEventListener('blur', () => arm(false));
  remove.addEventListener('click', () => (armed ? tell('removePhone', { phoneId: phone.id }) : arm(true)));
  entry.append(name, address, since, remove);
  return entry;
}

// ---------------------------------------------------------------------------------------------- start

localize();
document.documentElement.classList.toggle('tab', isTab);
const { browser, system } = browserAndSystem(navigator);
$('browser-name').value = system ? t('defaultBrowserName', browser, system) : browser;
api.storage.session.get('draft').then(({ draft }) => {
  if (draft && !$('pair-address').value) $('pair-address').value = draft;
});
connect();
