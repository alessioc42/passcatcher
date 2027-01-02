// The fixed vectors shared with the Java side.
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { test } from 'node:test';
import { CompanionError, deriveSession, importPairingKey, normalizeCode, pair } from '../lib/protocol.js';

const vectors = JSON.parse(readFileSync(new URL('../../src/test/resources/companion/vectors.json', import.meta.url)));
const bytes = (hex) => new Uint8Array(Buffer.from(hex, 'hex'));
const hex = (buffer) => Buffer.from(buffer).toString('hex');
const { subtle } = globalThis.crypto;
const sign = async (key, data) => hex(await subtle.sign('HMAC', key, data));

test('session keys and messages match', async () => {
  const hello = bytes(vectors.hello);
  const response = bytes(vectors.helloResponse);
  const base64url = (data) => Buffer.from(data).toString('base64url');
  const privateKey = await subtle.importKey('jwk', {
    kty: 'EC', crv: 'P-256', d: base64url(bytes(vectors.browserPrivate)),
    x: base64url(hello.subarray(1, 33)), y: base64url(hello.subarray(33, 65)),
  }, { name: 'ECDH', namedCurve: 'P-256' }, false, ['deriveBits']);

  const session = await deriveSession(await importPairingKey(bytes(vectors.bootKey)), privateKey, hello, response);
  assert.equal(hex(session.transcript), vectors.transcript);
  assert.ok(await subtle.verify('HMAC', session.confirm, response.subarray(113), session.transcript));

  const gcm = { name: 'AES-GCM', iv: new Uint8Array(12), additionalData: session.transcript };
  assert.equal(hex(await subtle.encrypt(gcm, session.toPhone, bytes(vectors.request))), vectors.sealedRequest);
  assert.equal(hex(await subtle.decrypt(gcm, session.toBrowser, bytes(vectors.sealedReply))), vectors.reply);

  const probe = new Uint8Array([1, 2, 3]);
  assert.equal(await sign(session.pairingKey, probe), await sign(await importPairingKey(bytes(vectors.pairingKey)), probe));
});

test('the typed code becomes the boot key that tags the hello', async (context) => {
  let sent;
  context.mock.method(globalThis, 'fetch', async (url, options) => {
    sent = options.body;
    return new Response(null, { status: 403 });
  });
  await assert.rejects(
    pair({ address: '127.0.0.1:1', code: normalizeCode(vectors.codeTyped), browserName: 'x' }),
    (error) => error instanceof CompanionError && error.reason === 'unrecognized');
  const tagged = Buffer.concat([Buffer.from('PCC1 hello'), sent.subarray(0, 97)]);
  assert.equal(hex(sent.subarray(97)), await sign(await importPairingKey(bytes(vectors.bootKey)), tagged));
});
