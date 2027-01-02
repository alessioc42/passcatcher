// The codes that the extension draws are those of the app, module by module. test.sh has the app's ones read by two
// independent decoders.
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { test } from 'node:test';
import { encodeCode128, encodeQr } from '../../../extension/lib/codes.js';

/** Repeatable, so that a failure can be looked at. */
let seed = 7;
const random = (limit) => (seed = (seed * 48271) % 2147483647) % limit;
const pick = (alphabet, length) => Array.from({ length }, () => alphabet[random(alphabet.length)]).join('');
const ASCII = Array.from({ length: 95 }, (_, i) => String.fromCharCode(32 + i)).join('');

const cases = [];
for (let length = 1; length <= 870; length += length < 40 ? 1 : 13) cases.push(['QR', '', pick(ASCII, length)]);
for (const length of [666, 667, 858, 859]) cases.push(['QR', '', pick(ASCII, length)]); // The limits of both levels.
for (const charset of ['utf-8', 'UTF8', 'iso-8859-1', 'ISO_8859_1', 'latin1', 'ISO-8859-2', 'ISO-8859-15', 'windows-1252', 'US-ASCII', 'ascii', 'no-such-charset']) {
  for (const text of ['ABC-123', 'Zürich – 5 €', 'Zürich', 'Łódź', 'šž€', '東京', '🎫 1']) cases.push(['QR', charset, text]);
}
for (let length = 1; length <= 85; length += 1) {
  cases.push(['C128', '', pick(ASCII, length)], ['C128', '', pick('0123456789', length)], ['C128', '', pick('0123456789AB', length)]);
}
cases.push(['C128', '', pick('0123456789', 160)], ['C128', '', pick('0123456789', 161)], ['C128', '', 'ä'], ['C128', '', 'a\nb'], ['C128', '', '12'], ['C128', '', '1']);

test('leaves Shift_JIS to the app', () => assert.throws(() => encodeQr('ABC', 'Shift_JIS')));

test('draws the same codes as the app', () => {
  const input = cases.map(([kind, charset, text]) => `${kind} ${charset} ${Buffer.from(text).toString('base64')}`).join('\n');
  const expected = execFileSync('java', ['-cp', process.env.PASSCATCHER_TEST_CLASSES, 'dev.alessioc42.passcatcher.CodeDump'],
    { input, encoding: 'utf8', maxBuffer: 1 << 26 }).trimEnd().split('\n');
  assert.equal(expected.length, cases.length);
  const bits = (row) => row.map((dark) => (dark ? '1' : '0')).join('');
  let drawn = 0;
  cases.forEach(([kind, charset, text], i) => {
    let result = 'refused';
    try {
      result = kind === 'QR' ? encodeQr(text, charset).map(bits).join('/') : bits(encodeCode128(text));
      drawn += 1;
    } catch { /* As the app should. */ }
    assert.ok(result === expected[i], `${kind} ${charset} ${JSON.stringify(text)}`);
  });
  assert.ok(drawn > 300, `${drawn} drawn`);
});
