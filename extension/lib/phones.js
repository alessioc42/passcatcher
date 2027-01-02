// Everything that needs the key of a phone: the list, connecting and sending. Keys stay in here.

import { NAME_BYTES, truncateUtf8 } from './format.js';
import * as pairings from './pairings.js';
import { CompanionError, pair, send } from './protocol.js';

/** The phones without their keys, oldest first. */
export const list = async () => (await pairings.list()).map(({ id, name, address }) => ({ id, name, address }));

export const { updateAddress, remove } = pairings;

/** Connects to the phone that shows `code`, and returns its entry in the list. */
export async function connect({ address, code, browserName, defaultName }, { signal } = {}) {
  const reply = await pair({ address, code, browserName, signal });
  if (reply.result !== 'paired') throw new CompanionError(reply.result);
  const name = truncateUtf8(reply.phoneName.trim(), NAME_BYTES) || defaultName;
  // Pairing the same phone again replaces it: the phone would not recognise the old key.
  const old = (await pairings.list()).filter((entry) => entry.name === name && entry.address === address);
  const { id } = await pairings.add({ name, address, key: reply.key });
  for (const entry of old) await pairings.remove(entry.id);
  return { id, name, address };
}

/** Sends once, see send() in protocol.js. */
export async function deliver({ phone, ...content }, { signal, connected } = {}) {
  const { key } = (await pairings.list()).find(({ id }) => id === phone.id) ?? {};
  if (!key) throw new CompanionError('unrecognized');
  return send({ ...content, address: phone.address, key, signal, connected });
}
