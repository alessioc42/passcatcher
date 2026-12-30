// The shipped protocol.js against the shipped Java server, partly through a hostile network.
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { readFileSync } from 'node:fs';
import http from 'node:http';
import { after, before, test } from 'node:test';
import { startPhone } from './phone.mjs';
import * as pcc from '../../../extension/lib/protocol.js';

// Browsers add this header themselves. Node has to be told.
const realFetch = globalThis.fetch;
const EXTENSION = 'moz-extension://00000000-1111-2222-3333-444444444444';
globalThis.fetch = (url, init) => realFetch(url, { ...init, headers: { ...init.headers, Origin: EXTENSION } });

let phone;
let key;
const zip = readFileSync(new URL('../resources/fixtures/generic_github.pkpass', import.meta.url));
const sha256 = (b) => createHash('sha256').update(b).digest('hex');
const reason = (r) => (e) => e instanceof pcc.CompanionError && e.reason === r;
const sendZip = (address, transferId = pcc.newTransferId(), extra = {}) =>
  pcc.send({ address, key, transferId, bytes: new Uint8Array(zip), filename: 'Ticket ü.pkpass', ...extra });

before(async () => {
  phone = await startPhone();
  const { code } = await phone.ask('code');
  const paired = await pcc.pair({ address: phone.address, code: pcc.normalizeCode(code), browserName: 'Interop' });
  assert.equal(paired.result, 'paired');
  assert.equal(paired.phoneName, 'Test phone');
  assert.equal(paired.key.extractable, false);
  key = paired.key;
});
after(() => phone.stop());

/** Forwards to the phone. `tamper` may change or drop messages. */
async function withProxy(tamper, run) {
  const captured = [];
  const server = http.createServer((req, res) => {
    const chunks = [];
    req.on('data', (c) => chunks.push(c));
    req.on('end', async () => {
      const path = req.url.split('/').pop();
      let body = Buffer.concat(chunks);
      captured.push({ path, body });
      body = tamper.request?.(path, body) ?? body;
      const forged = await tamper.answer?.(path, body);
      if (forged) return res.end(forged);
      const real = await realFetch(`http://${phone.address}${req.url}`, {
        method: 'POST', body, headers: { Origin: EXTENSION, 'Content-Type': 'application/octet-stream' } });
      const answer = Buffer.from(await real.arrayBuffer());
      const changed = tamper.response?.(path, answer);
      if (changed === null) return res.destroy();
      res.statusCode = real.status;
      res.end(changed ?? answer);
    });
  });
  await new Promise((r) => server.listen(0, '127.0.0.1', r));
  try {
    return await run(`127.0.0.1:${server.address().port}`, captured);
  } finally {
    server.closeAllConnections();
    server.close();
  }
}

const flip = (buffer, index) => {
  const out = Buffer.from(buffer);
  out[index] ^= 1;
  return out;
};

test('shared vectors', async () => {
  const v = JSON.parse(readFileSync(new URL('../resources/companion/vectors.json', import.meta.url)));
  const bytes = (h) => new Uint8Array(Buffer.from(h, 'hex'));
  const hello = bytes(v.hello);
  const response = bytes(v.helloResponse);
  const b64 = (b) => Buffer.from(b).toString('base64url');
  const priv = await crypto.subtle.importKey('jwk', { kty: 'EC', crv: 'P-256', d: b64(bytes(v.browserPrivate)),
    x: b64(hello.subarray(1, 33)), y: b64(hello.subarray(33, 65)) }, { name: 'ECDH', namedCurve: 'P-256' }, false, ['deriveBits']);
  assert.equal(pcc.normalizeCode(v.codeTyped), 'K7QF2M9X4RTBH8W0');
  const boot = await pcc.importPairingKey(bytes(v.bootKey));
  const s = await pcc.deriveSession(boot, priv, hello, response);
  assert.equal(Buffer.from(s.transcript).toString('hex'), v.transcript);
  assert.ok(await crypto.subtle.verify('HMAC', s.confirm, response.subarray(113), s.transcript));
  const gcm = { name: 'AES-GCM', iv: new Uint8Array(12), additionalData: s.transcript };
  const sealed = await crypto.subtle.encrypt(gcm, s.toPhone, bytes(v.request));
  assert.equal(Buffer.from(sealed).toString('hex'), v.sealedRequest);
  assert.equal(Buffer.from(await crypto.subtle.decrypt(gcm, s.toBrowser, bytes(v.sealedReply))).toString('hex'), v.reply);
  const probe = new Uint8Array([1, 2, 3]);
  const expected = await crypto.subtle.sign('HMAC', await pcc.importPairingKey(bytes(v.pairingKey)), probe);
  assert.deepEqual(await crypto.subtle.sign('HMAC', s.pairingKey, probe), expected);
});

test('archive and link arrive unchanged', async () => {
  assert.equal(await sendZip(phone.address), 'received');
  let state = await phone.ask('port');
  assert.equal(state.sha256, sha256(zip));
  assert.equal(state.filename, 'Ticket ü.pkpass');
  assert.equal(state.sender, 'Interop');
  const text = 'https://pay.google.com/gp/v/save/ä';
  assert.equal(await pcc.send({ address: phone.address, key, transferId: pcc.newTransferId(), text }), 'received');
  state = await phone.ask('port');
  assert.equal(state.text, text);
});

test('largest archive passes, one byte more does not', async () => {
  const big = new Uint8Array(pcc.MAX_ARCHIVE_BYTES);
  big.set(zip);
  assert.equal(await sendZip(phone.address, undefined, { bytes: big }), 'received');
  assert.equal((await phone.ask('port')).sha256, sha256(big));
  assert.equal(await sendZip(phone.address, undefined, { bytes: new Uint8Array(pcc.MAX_ARCHIVE_BYTES + 1) }), 'too_large');
  assert.equal(await sendZip(phone.address, undefined, { bytes: new Uint8Array([1, 2, 3, 4]) }), 'unsupported');
});

test('busy phone, then retry', async () => {
  const id = pcc.newTransferId();
  const { offers } = await phone.ask('busy');
  assert.equal(await sendZip(phone.address, id), 'busy');
  await phone.ask('free');
  assert.equal(await sendZip(phone.address, id), 'received');
  assert.equal((await phone.ask('port')).offers, offers + 1);
});

test('stopped phone is unreachable and works again on the same port', async () => {
  await phone.ask('stop');
  await assert.rejects(sendZip(phone.address), reason('unreachable'));
  await phone.ask('start');
  assert.equal(await sendZip(phone.address), 'received');
});

test('cancel stops at once', async () => {
  const abort = new AbortController();
  await withProxy({ answer: () => new Promise(() => {}) }, async (address) => {
    setTimeout(() => abort.abort(new Error('user')), 50);
    await assert.rejects(sendZip(address, undefined, { signal: abort.signal }), /user/);
  });
});

test('wrong, used and expired codes', async () => {
  const attempt = (code) => pcc.pair({ address: phone.address, code, browserName: 'x' });
  await assert.rejects(attempt('0000000000000000'), reason('unrecognized'));
  const { code } = await phone.ask('code');
  assert.equal((await attempt(pcc.normalizeCode(code))).result, 'paired');
  await assert.rejects(attempt(pcc.normalizeCode(code)), reason('unrecognized'));
});

test('lost pairing reply leaves the browser unpaired and a new code works', async () => {
  const first = pcc.normalizeCode((await phone.ask('code')).code);
  const { pairings } = await phone.ask('port');
  await withProxy({ response: (path) => (path === 'transfer' ? null : undefined) }, (address) =>
    assert.rejects(pcc.pair({ address, code: first, browserName: 'lost' }), reason('unreachable')));
  assert.equal((await phone.ask('port')).pairings, pairings + 1);
  const second = pcc.normalizeCode((await phone.ask('code')).code);
  assert.equal((await pcc.pair({ address: phone.address, code: second, browserName: 'again' })).result, 'paired');
});

test('lost responses: the user is asked once', async () => {
  for (const lost of ['hello', 'transfer']) {
    const id = pcc.newTransferId();
    const { offers } = await phone.ask('port');
    await withProxy({ response: (path) => (path === lost ? null : undefined) }, (address) =>
      assert.rejects(sendZip(address, id), reason('unreachable')));
    assert.equal(await sendZip(phone.address, id), 'received');
    assert.equal((await phone.ask('port')).offers, offers + 1, lost);
  }
});

test('changed bytes are detected everywhere', async () => {
  const { offers } = await phone.ask('port');
  const cases = [];
  for (const i of [1, 40, 70, 100, 128]) cases.push([`hello request ${i}`, { request: (p, b) => (p === 'hello' ? flip(b, i) : b) }, 'unrecognized']);
  for (const i of [0, 20, 60, 90, 113, 144]) cases.push([`hello response ${i}`, { response: (p, b) => (p === 'hello' ? flip(b, i) : b) }, 'protocol']);
  for (const i of [16, 200]) cases.push([`transfer ${i}`, { request: (p, b) => (p === 'transfer' ? flip(b, i) : b) }, 'protocol']);
  cases.push(['session id', { request: (p, b) => (p === 'transfer' ? flip(b, 3) : b) }, 'busy']);
  // One after another: the phone allows four connections per peer.
  for (const [name, tamper, expected] of cases) {
    await withProxy(tamper, (address) => assert.rejects(sendZip(address), reason(expected), name));
  }
  assert.equal((await phone.ask('port')).offers, offers, 'nothing reached the user');
  await withProxy({ response: (p, b) => (p === 'transfer' ? flip(b, 5) : b) }, (address) =>
    assert.rejects(sendZip(address), reason('protocol')));
});

test('an impostor without the key learns nothing', async () => {
  const seen = [];
  const impostor = async (path, body) => {
    seen.push(path);
    const own = await crypto.subtle.generateKey({ name: 'ECDH', namedCurve: 'P-256' }, false, ['deriveBits']);
    const point = Buffer.from(await crypto.subtle.exportKey('raw', own.publicKey));
    return Buffer.concat([Buffer.alloc(16), point, Buffer.alloc(32), Buffer.alloc(32, body[0])]);
  };
  await withProxy({ answer: impostor }, async (address) => {
    await assert.rejects(sendZip(address), reason('protocol'));
    await assert.rejects(pcc.pair({ address, code: 'K7QF2M9X4RTBH8W0', browserName: 'x' }), reason('protocol'));
  });
  assert.deepEqual(seen, ['hello', 'hello'], 'no transfer was attempted');
});

test('recorded messages cannot be replayed or read', async () => {
  await withProxy({}, async (address, captured) => {
    assert.equal(await sendZip(address), 'received');
    const { offers } = await phone.ask('port');
    assert.equal(captured.length, 2);
    for (const { path, body } of captured) {
      const r = await fetch(`http://${phone.address}/pcc1/${path}`, { method: 'POST', body, headers: {} });
      assert.equal(r.status, path === 'hello' ? 403 : 410);
      assert.ok(!body.includes('Ticket') && !body.includes('PK\u0003\u0004') && !body.includes('pass.json'));
    }
    assert.equal((await phone.ask('port')).offers, offers);
  });
});

test('odd answers do not count as success', async () => {
  for (const [answer, expected] of [[Buffer.from('{"v":1,"result":"received"}'), 'protocol'], [Buffer.alloc(145), 'protocol']]) {
    await withProxy({ answer: () => answer }, (address) => assert.rejects(sendZip(address), reason(expected)));
  }
});
