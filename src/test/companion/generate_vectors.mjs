// Prints fixed PCC1 test vectors. Uses node:crypto directly, so it is independent of both implementations.
import { createCipheriv, createECDH, createHash, createHmac, hkdfSync } from 'node:crypto';

const hex = (b) => Buffer.from(b).toString('hex');
const lp = (b) => { const n = Buffer.alloc(4); n.writeUInt32BE(b.length); return Buffer.concat([n, b]); };
const hmac = (k, ...p) => createHmac('sha256', k).update(Buffer.concat(p)).digest();
const kdf = (ikm, salt, info) => Buffer.from(hkdfSync('sha256', ikm, salt, info, 32));
const seal = (key, aad, data) => {
  const c = createCipheriv('aes-256-gcm', key, Buffer.alloc(12)).setAAD(aad);
  return Buffer.concat([c.update(data), c.final(), c.getAuthTag()]);
};
const key = (seed) => {
  const e = createECDH('prime256v1');
  e.setPrivateKey(createHash('sha256').update(seed).digest());
  return e;
};

const codeTyped = 'k7qf-2m9x 4rtb-h8wO';
const browser = key('PCC1 vector browser');
const phone = key('PCC1 vector phone');
const nonce = (s) => createHash('sha256').update(s).digest();
const boot = kdf(Buffer.from('K7QF2M9X4RTBH8W0'), Buffer.alloc(32), 'PCC1 pairing code');
const head = Buffer.concat([browser.getPublicKey(), nonce('PCC1 vector nb')]);
const hello = Buffer.concat([head, hmac(boot, Buffer.from('PCC1 hello'), head)]);
const answer = Buffer.concat([nonce('PCC1 vector sid').subarray(0, 16), phone.getPublicKey(), nonce('PCC1 vector np')]);
const th = createHash('sha256').update(Buffer.concat([lp(Buffer.from('PCC1 session')), lp(hello), lp(answer)])).digest();
const salt = hmac(boot, Buffer.from('PCC1 mix'), th);
const z = browser.computeSecret(phone.getPublicKey());
const request = Buffer.concat([lp(Buffer.from('{"v":1,"kind":"pair","name":"Vector"}')), Buffer.alloc(0)]);
const reply = Buffer.from('{"v":1,"result":"paired","name":"Phone"}');

console.log(JSON.stringify({
  codeTyped,
  bootKey: hex(boot),
  browserPrivate: hex(browser.getPrivateKey()),
  phonePrivate: hex(phone.getPrivateKey()),
  hello: hex(hello),
  helloResponse: hex(Buffer.concat([answer, hmac(kdf(z, salt, 'PCC1 confirm'), th)])),
  transcript: hex(th),
  pairingKey: hex(kdf(z, salt, 'PCC1 psk')),
  request: hex(request),
  sealedRequest: hex(seal(kdf(z, salt, 'PCC1 b2p'), th, request)),
  reply: hex(reply),
  sealedReply: hex(seal(kdf(z, salt, 'PCC1 p2b'), th, reply)),
}, null, 2));
