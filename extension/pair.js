// Pairing and the list of paired phones.

import { browserAndSystem, formatCode, truncateUtf8 } from './lib/format.js';
import { localize, t } from './lib/i18n.js';
import * as pairings from './lib/pairings.js';
import { CompanionError, normalizeCode, pair, parseAddress } from './lib/protocol.js';

const NAME_BYTES = 64;
const $ = (id) => document.getElementById(id);
const form = $('form');
const address = $('address');
const code = $('code');
const name = $('name');
const button = $('pair');
const status = $('status');
const list = $('phone-list');
const changes = new BroadcastChannel('passcatcher-companion');

function setStatus(state, message, reason = '') {
  status.dataset.state = state;
  status.dataset.reason = reason;
  status.textContent = message;
}

function fail(reason) {
  const messages = {
    invalid_address: () => t('errorAddress'),
    invalid_code: () => t('errorCode'),
    invalid_name: () => t('errorName'),
    unreachable: () => t('pairUnreachable'),
    unrecognized: () => t('pairUnrecognized'),
    busy: () => t('pairBusy'),
    full: () => t('pairFull'),
    protocol: () => t('pairProtocol'),
    unsupported: () => t('pairProtocol'),
    storage: () => t('errorStorage'),
  };
  const known = Object.hasOwn(messages, reason) ? reason : 'protocol';
  setStatus('error', messages[known](), known);
}

function invalid(field, reason) {
  field.setAttribute('aria-invalid', 'true');
  fail(reason);
  field.focus();
}

async function submit() {
  for (const field of [address, code, name]) field.setAttribute('aria-invalid', 'false');
  const target = parseAddress(address.value);
  if (!target) return invalid(address, 'invalid_address');
  const secret = normalizeCode(code.value);
  if (!secret) return invalid(code, 'invalid_code');
  const browserName = truncateUtf8(name.value.trim(), NAME_BYTES);
  if (!browserName) return invalid(name, 'invalid_name');

  button.disabled = true;
  setStatus('pairing', t('pairWorking'));
  try {
    const reply = await pair({ address: target, code: secret, browserName });
    if (reply.result !== 'paired') return fail(reply.result);
    const phoneName = truncateUtf8(reply.phoneName.trim(), NAME_BYTES) || t('defaultPhoneName');
    try {
      await pairings.add({ name: phoneName, address: target, key: reply.key });
    } catch {
      return fail('storage');
    }
    code.value = '';
    changes.postMessage('phones');
    await showPhones();
    setStatus('paired', t('pairDone', phoneName));
  } catch (error) {
    fail(error instanceof CompanionError ? error.reason : 'protocol');
  } finally {
    button.disabled = false;
  }
}

function phoneEntry(phone) {
  const entry = document.createElement('li');

  const field = document.createElement('div');
  field.className = 'field';
  const label = document.createElement('label');
  label.htmlFor = `phone-${phone.id}`;
  label.textContent = t('phoneNameLabel');
  const input = document.createElement('input');
  input.id = `phone-${phone.id}`;
  input.type = 'text';
  input.value = phone.name;
  let saved = phone.name;
  input.addEventListener('change', async () => {
    const next = truncateUtf8(input.value.trim(), NAME_BYTES);
    if (!next) {
      input.value = saved;
      return;
    }
    try {
      await pairings.rename(phone.id, next);
    } catch {
      fail('storage');
      return;
    }
    saved = input.value = next;
    changes.postMessage('phones');
    setStatus('idle', t('phoneRenamed'), 'renamed');
  });
  field.append(label, input);

  const details = document.createElement('p');
  details.className = 'muted';
  details.textContent = t('phoneDetails', phone.address, new Date(phone.createdAt).toLocaleDateString());

  // Removing takes two clicks, so that one slip does not lose a pairing.
  const removeButton = document.createElement('button');
  removeButton.type = 'button';
  removeButton.textContent = t('remove');
  let armed = false;
  const arm = (value) => {
    armed = value;
    removeButton.textContent = value ? t('removeConfirm') : t('remove');
    removeButton.classList.toggle('danger', value);
  };
  removeButton.addEventListener('blur', () => arm(false));
  removeButton.addEventListener('click', async () => {
    if (!armed) {
      arm(true);
      return;
    }
    try {
      await pairings.remove(phone.id);
    } catch {
      fail('storage');
      return;
    }
    changes.postMessage('phones');
    await showPhones();
    setStatus('idle', t('phoneRemoved'), 'removed');
  });

  entry.append(field, details, removeButton);
  return entry;
}

async function showPhones() {
  let phones;
  try {
    phones = await pairings.list();
  } catch {
    fail('storage');
    return;
  }
  list.replaceChildren(...phones.map(phoneEntry));
  $('no-phones').hidden = phones.length > 0;
}

code.addEventListener('input', () => {
  const formatted = formatCode(code.value, code.selectionStart ?? code.value.length);
  if (formatted.value === code.value) return;
  code.value = formatted.value;
  code.setSelectionRange(formatted.caret, formatted.caret);
});
name.addEventListener('input', () => {
  const cut = truncateUtf8(name.value, NAME_BYTES);
  if (cut !== name.value) name.value = cut;
});
form.addEventListener('submit', (event) => {
  event.preventDefault();
  if (!button.disabled) submit();
});

localize();
const { browser, system } = browserAndSystem(navigator);
name.value = system ? t('defaultBrowserName', browser, system) : browser;
showPhones();
