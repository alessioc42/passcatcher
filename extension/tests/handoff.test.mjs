import assert from 'node:assert/strict';
import { test } from 'node:test';
import { downloadHandoff, fileUrl, hostOf, linkHandoff, originPattern } from '../lib/handoff.js';

test('links to pass files are fetched, other web links are sent as text', () => {
  assert.deepEqual(linkHandoff('https://example.com/a.pkpass?t=1'),
    { kind: 'file', url: 'https://example.com/a.pkpass?t=1', filename: 'a.pkpass' });
  assert.deepEqual(linkHandoff('http://example.com/a.pkpass'),
    { kind: 'file', url: 'http://example.com/a.pkpass', filename: 'a.pkpass' });
  assert.deepEqual(linkHandoff('https://pay.google.com/gp/v/save/abc'),
    { kind: 'text', text: 'https://pay.google.com/gp/v/save/abc' });
  for (const url of ['javascript:alert(1)', 'data:text/plain,x', 'file:///a.pkpass', 'mailto:a@b.c', '', undefined]) {
    assert.equal(linkHandoff(url), null, String(url));
  }
});

test('a caught download keeps what can be read and the bare filename', () => {
  assert.deepEqual(downloadHandoff({ id: 7, url: 'https://a.example/get', finalUrl: 'https://b.example/x', filename: '/home/u/x.pkpass' }),
    { kind: 'file', url: 'https://b.example/x', filename: 'x.pkpass', download: 7 });
  assert.deepEqual(downloadHandoff({ id: 8, url: 'https://a.example/get', finalUrl: '', filename: '' }),
    { kind: 'file', url: 'https://a.example/get', filename: null, download: 8 });
  for (const url of ['blob:https://a.example/1', 'data:application/vnd.apple.pkpass;base64,UEs=']) {
    assert.equal(downloadHandoff({ url, filename: 'x.pkpass' }).url, url);
  }
  for (const url of ['blob:null/1', 'file:///a.pkpass', 'about:blank', '']) {
    assert.equal(downloadHandoff({ url, filename: 'x.pkpass' }).url, null, url);
  }
});

test('permission patterns name one site and have no port', () => {
  assert.equal(originPattern('https://example.com:8443/a?b'), 'https://example.com/*');
  assert.equal(originPattern('https://user:secret@example.com/a'), 'https://example.com/*');
  assert.equal(originPattern('http://example.com:4321/a'), 'http://example.com/*');
  assert.equal(originPattern('blob:https://example.com:8443/1'), 'https://example.com/*');
  for (const url of ['blob:null/1', 'data:text/plain,x', 'file:///etc/passwd', 'https://', null]) {
    assert.equal(originPattern(url), null, String(url));
  }
});

test('the user sees the name of the site only', () => {
  assert.equal(hostOf('https://user:secret@shop.example:8443/a?token=1'), 'shop.example');
  assert.equal(hostOf('blob:https://shop.example:8443/1'), 'shop.example');
  for (const url of ['data:text/plain,x', 'nonsense', undefined]) assert.equal(hostOf(url), null, String(url));
});

test('paths become file URLs, whatever is in the name', () => {
  assert.equal(fileUrl('/home/u/Down loads/50% #1? ä.pkpass'), 'file:///home/u/Down%20loads/50%25%20%231%3F%20%C3%A4.pkpass');
  assert.equal(fileUrl('/home/u/a\\b.pkpass'), 'file:///home/u/a%5Cb.pkpass');
  assert.equal(fileUrl('C:\\Users\\u\\a b.pkpass'), 'file:///C:/Users/u/a%20b.pkpass');
  assert.equal(fileUrl('\\\\server\\share\\a.pkpass'), 'file://server/share/a.pkpass');
});
