import assert from 'node:assert/strict';
import { test } from 'node:test';
import { downloadHandoff, linkHandoff, originPattern } from '../lib/handoff.js';

test('links to pass files are fetched, other web links are sent as text', () => {
  assert.deepEqual(linkHandoff('https://example.com/a.pkpass?t=1'),
    { kind: 'file', url: 'https://example.com/a.pkpass?t=1', filename: 'a.pkpass' });
  assert.deepEqual(linkHandoff('http://example.com/a.pkpass'), { kind: 'file', url: null, filename: 'a.pkpass' });
  assert.deepEqual(linkHandoff('https://pay.google.com/gp/v/save/abc'),
    { kind: 'text', text: 'https://pay.google.com/gp/v/save/abc' });
  for (const url of ['javascript:alert(1)', 'data:text/plain,x', 'file:///a.pkpass', 'mailto:a@b.c', '', undefined]) {
    assert.equal(linkHandoff(url), null, String(url));
  }
});

test('a caught download keeps only web URLs and the bare filename', () => {
  assert.deepEqual(downloadHandoff({ url: 'https://a.example/get', finalUrl: 'https://b.example/x', filename: '/home/u/x.pkpass' }),
    { kind: 'file', url: 'https://b.example/x', filename: 'x.pkpass', downloaded: true });
  assert.deepEqual(downloadHandoff({ url: 'https://a.example/get', finalUrl: '', filename: '' }),
    { kind: 'file', url: 'https://a.example/get', filename: null, downloaded: true });
  for (const url of ['blob:https://a.example/1', 'data:application/vnd.apple.pkpass;base64,UEs=']) {
    assert.equal(downloadHandoff({ url, filename: 'x.pkpass' }).url, null);
  }
});

test('permission patterns are https only and have no port', () => {
  assert.equal(originPattern('https://example.com:8443/a?b'), 'https://example.com/*');
  assert.equal(originPattern('https://user:secret@example.com/a'), 'https://example.com/*');
  for (const url of ['http://example.com/a', 'blob:https://example.com/1', 'https://', null]) {
    assert.equal(originPattern(url), null, String(url));
  }
});
