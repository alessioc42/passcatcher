import assert from 'node:assert/strict';
import { test } from 'node:test';
import { browserAndSystem, formatCode, truncateUtf8 } from '../lib/format.js';
import { DEFAULT_PORT, normalizeCode, parseAddress } from '../lib/protocol.js';

test('addresses must be private IPv4, the port is optional', () => {
  assert.equal(parseAddress(' 192.168.1.20 '), `192.168.1.20:${DEFAULT_PORT}`);
  assert.equal(parseAddress('http://10.0.0.1:1234/'), '10.0.0.1:1234');
  assert.equal(parseAddress('172.31.255.255'), `172.31.255.255:${DEFAULT_PORT}`);
  assert.equal(parseAddress('100.101.102.103'), `100.101.102.103:${DEFAULT_PORT}`);
  assert.equal(parseAddress('127.0.0.1:5'), '127.0.0.1:5');
  for (const input of ['8.8.8.8', '100.63.0.1', '100.128.0.1', '172.32.0.1', '192.169.0.1', '192.168.1.256', '192.168.1.1:0', '192.168.1.1:65536',
    'phone.local', 'https://192.168.1.1', '192.168.1.1/path', '', undefined]) {
    assert.equal(parseAddress(input), null, String(input));
  }
});

test('codes accept look-alikes, spaces and hyphens', () => {
  assert.equal(normalizeCode('k7qf-2m9x-4rtb-h8wc'), 'K7QF2M9X4RTBH8WC');
  assert.equal(normalizeCode('OoIi Ll00-0000-0000'), '0011110000000000');
  for (const input of ['K7QF2M9X4RTBH8W', 'K7QF2M9X4RTBH8WCA', 'U7QF2M9X4RTBH8WC', '', undefined]) {
    assert.equal(normalizeCode(input), null, String(input));
  }
});

test('the code field groups by four and keeps the caret in place', () => {
  assert.deepEqual(formatCode('k7qf2m9x4rtbh8wcextra'), { value: 'K7QF-2M9X-4RTB-H8WC', caret: 19 });
  assert.deepEqual(formatCode('k7qf2'), { value: 'K7QF-2', caret: 6 });
  assert.deepEqual(formatCode('k7qf-'), { value: 'K7QF', caret: 4 });
  // A character typed into the middle pushes the rest along.
  assert.deepEqual(formatCode('K7QFA-2M9X', 5), { value: 'K7QF-A2M9-X', caret: 6 });
  assert.equal(normalizeCode(formatCode('oil0oil0oil0oil0').value), '0110011001100110');
});

test('names are cut at 64 UTF-8 bytes without splitting a character', () => {
  assert.equal(truncateUtf8('a'.repeat(70), 64), 'a'.repeat(64));
  assert.equal(truncateUtf8('ü'.repeat(40), 64), 'ü'.repeat(32));
  assert.equal(truncateUtf8(`${'a'.repeat(62)}😀`, 64), 'a'.repeat(62));
});

test('the default browser name knows browser and system', () => {
  assert.deepEqual(browserAndSystem({ userAgent: 'Mozilla/5.0 (X11; Linux x86_64; rv:162.0) Gecko/20100101 Firefox/162.0' }),
    { browser: 'Firefox', system: 'Linux' });
  assert.deepEqual(browserAndSystem({
    userAgent: 'Mozilla/5.0 (Windows NT 10.0) Chrome/150 Safari/537.36',
    userAgentData: { brands: [{ brand: 'Chromium' }, { brand: 'Google Chrome' }] },
  }), { browser: 'Chrome', system: 'Windows' });
  assert.deepEqual(browserAndSystem({ userAgent: 'Mozilla/5.0 (Macintosh) Chrome/150 Edg/150' }),
    { browser: 'Edge', system: 'macOS' });
  assert.deepEqual(browserAndSystem({}), { browser: 'Chromium', system: null });
});
