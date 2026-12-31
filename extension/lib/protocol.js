// Browser side of PCC1 (docs/companion-protocol.md). Uses only fetch and Web Crypto, no extension APIs.

export const DEFAULT_PORT = 47837;
export const MAX_ARCHIVE_BYTES = 16 * 1024 * 1024;
export const MAX_TEXT_BYTES = 512 * 1024;

const subtle = globalThis.crypto.subtle;
const encoder = new TextEncoder();
const CURVE = { name: 'ECDH', namedCurve: 'P-256' };
const HMAC = { name: 'HMAC', hash: 'SHA-256', length: 256 };
const CODE = /^[0-9A-HJKMNP-TV-Z]{16}$/;

/**
 * `reason` is one of:
 * - `unreachable`: no usable answer. The phone may be asleep or not receiving.
 * - `unrecognized`: the phone rejected our key. Not authenticated, so only a hint.
 * - `busy`: the phone is handling something else. Worth trying again.
 * - `protocol`: the answer is not from our phone, or the versions do not match.
 */
export class CompanionError extends Error {
  constructor(reason, detail) {
    super(detail ?? reason);
    this.name = 'CompanionError';
    this.reason = reason;
  }
}

function concat(...parts) {
  const out = new Uint8Array(parts.reduce((n, p) => n + p.length, 0));
  let offset = 0;
  for (const part of parts) {
    out.set(part, offset);
    offset += part.length;
  }
  return out;
}

function u32(value) {
  const out = new Uint8Array(4);
  new DataView(out.buffer).setUint32(0, value);
  return out;
}

const prefixed = (bytes) => concat(u32(bytes.length), bytes);
const hmac = async (key, ...parts) => new Uint8Array(await subtle.sign('HMAC', key, concat(...parts)));
const hkdf = (salt, label) => ({ name: 'HKDF', hash: 'SHA-256', salt, info: encoder.encode(label) });

/** Accepts `192.168.1.20` or `192.168.1.20:47837`. Returns `ip:port`, or null. */
export function parseAddress(input) {
  const match = /^\s*(?:http:\/\/)?(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})(?::(\d{1,5}))?\/?\s*$/.exec(input ?? '');
  if (!match) return null;
  const [a, b, c, d] = match.slice(1, 5).map(Number);
  const port = match[5] === undefined ? DEFAULT_PORT : Number(match[5]);
  if ([a, b, c, d].some((n) => n > 255) || port < 1 || port > 65535) return null;
  // 100.64.0.0/10 is what Tailscale and NetBird use.
  const local = a === 10 || a === 127 || (a === 100 && b >= 64 && b <= 127) || (a === 172 && b >= 16 && b <= 31) || (a === 192 && b === 168);
  return local ? `${a}.${b}.${c}.${d}:${port}` : null;
}

/** Returns the canonical 16 characters, or null. */
export function normalizeCode(input) {
  const code = (input ?? '').toUpperCase().replace(/[\s-]/g, '').replace(/O/g, '0').replace(/[IL]/g, '1');
  return CODE.test(code) ? code : null;
}

export function newTransferId() {
  return Array.from(crypto.getRandomValues(new Uint8Array(16)), (b) => b.toString(16).padStart(2, '0')).join('');
}

/** Imports 32 raw bytes as a key that scripts cannot export again. */
export function importPairingKey(raw) {
  return subtle.importKey('raw', raw, HMAC, false, ['sign']);
}

async function bootKey(code) {
  const ikm = await subtle.importKey('raw', encoder.encode(code), 'HKDF', false, ['deriveKey']);
  return subtle.deriveKey(hkdf(new Uint8Array(32), 'PCC1 pairing code'), ikm, HMAC, false, ['sign']);
}

let request = (url, options) => fetch(url, options);
/** Makes the requests to the phone go through something else that works like fetch(). */
export const setRequest = (own) => { request = own; };

async function post(address, path, body, timeoutMs, signal) {
  const timeout = AbortSignal.timeout(timeoutMs);
  let response;
  try {
    response = await request(`http://${address}/pcc1/${path}`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/octet-stream' },
      body,
      cache: 'no-store',
      credentials: 'omit',
      redirect: 'error',
      referrerPolicy: 'no-referrer',
      signal: signal ? AbortSignal.any([signal, timeout]) : timeout,
    });
    if (response.status === 200) return new Uint8Array(await response.arrayBuffer());
  } catch (error) {
    if (signal?.aborted) throw signal.reason;
    throw new CompanionError('unreachable', String(error));
  }
  if (response.status === 403) throw new CompanionError('unrecognized');
  if (response.status === 503 || response.status === 410) throw new CompanionError('busy');
  throw new CompanionError('protocol', `HTTP ${response.status}`);
}

/** Everything both sides derive. Exported for the shared test vectors. */
export async function deriveSession(key, privateKey, hello, response) {
  const sidPointNonce = response.subarray(0, 113);
  const transcript = new Uint8Array(await subtle.digest('SHA-256', concat(
    prefixed(encoder.encode('PCC1 session')), prefixed(hello), prefixed(sidPointNonce))));
  const salt = await hmac(key, encoder.encode('PCC1 mix'), transcript);
  const phonePoint = await subtle.importKey('raw', sidPointNonce.subarray(16, 81), CURVE, false, []);
  const secret = await subtle.importKey('raw',
    await subtle.deriveBits({ name: 'ECDH', public: phonePoint }, privateKey, 256), 'HKDF', false, ['deriveKey']);
  const derive = (label, type, uses) => subtle.deriveKey(hkdf(salt, label), secret, type, false, uses);
  const aes = { name: 'AES-GCM', length: 256 };
  return {
    transcript,
    confirm: await derive('PCC1 confirm', HMAC, ['verify']),
    toPhone: await derive('PCC1 b2p', aes, ['encrypt']),
    toBrowser: await derive('PCC1 p2b', aes, ['decrypt']),
    pairingKey: await derive('PCC1 psk', HMAC, ['sign']),
  };
}

async function openSession(address, key, signal) {
  const own = await subtle.generateKey(CURVE, false, ['deriveBits']);
  const point = new Uint8Array(await subtle.exportKey('raw', own.publicKey));
  const nonce = crypto.getRandomValues(new Uint8Array(32));
  const hello = concat(point, nonce, await hmac(key, encoder.encode('PCC1 hello'), point, nonce));
  const response = await post(address, 'hello', hello, 5000, signal);
  if (response.length !== 145) throw new CompanionError('protocol', 'Bad hello length');
  let session;
  try {
    session = await deriveSession(key, own.privateKey, hello, response);
  } catch (error) {
    throw new CompanionError('protocol', String(error));
  }
  // Nothing private leaves the browser before the phone has proven that it knows the key.
  if (!(await subtle.verify('HMAC', session.confirm, response.subarray(113), session.transcript))) {
    throw new CompanionError('protocol', 'Phone could not prove its identity');
  }
  return { ...session, sid: response.slice(0, 16) };
}

async function exchange(address, session, header, content, signal) {
  const gcm = { name: 'AES-GCM', iv: new Uint8Array(12), additionalData: session.transcript };
  const payload = concat(prefixed(encoder.encode(JSON.stringify({ v: 1, ...header }))), content);
  const sealed = new Uint8Array(await subtle.encrypt(gcm, session.toPhone, payload));
  const response = await post(address, 'transfer', concat(session.sid, sealed), 130000, signal);
  try {
    return JSON.parse(new TextDecoder().decode(await subtle.decrypt(gcm, session.toBrowser, response)));
  } catch (error) {
    throw new CompanionError('protocol', String(error));
  }
}

/**
 * Pairs with the phone that shows `code`.
 * @returns {Promise<{result: 'paired', phoneName: string, key: CryptoKey} | {result: string}>}
 */
export async function pair({ address, code, browserName, signal }) {
  const session = await openSession(address, await bootKey(code), signal);
  const reply = await exchange(address, session, { kind: 'pair', name: browserName }, new Uint8Array(), signal);
  if (reply.result !== 'paired') return { result: String(reply.result) };
  return { result: 'paired', phoneName: String(reply.name ?? ''), key: session.pairingKey };
}

/**
 * Sends one pass (`bytes`) or link (`text`). `connected` is called once the phone has proven who it is.
 * @returns {Promise<'received' | 'busy' | 'too_large' | 'unsupported'>}
 */
export async function send({ address, key, transferId, bytes, filename, text, signal, connected }) {
  const archive = bytes !== undefined;
  const content = archive ? bytes : encoder.encode(text);
  if (content.length > (archive ? MAX_ARCHIVE_BYTES : MAX_TEXT_BYTES)) return 'too_large';
  const session = await openSession(address, key, signal);
  connected?.();
  const header = archive
    ? { kind: 'archive', transferId, ...(filename ? { filename: filename.slice(0, 255) } : {}) }
    : { kind: 'text', transferId };
  return String((await exchange(address, session, header, content, signal)).result);
}
