import assert from 'node:assert/strict';
import { test } from 'node:test';
import { baseName, filenameFrom, isPassDownload, isPassResponse, isPassFileUrl, looksLikeZip } from '../lib/detect.js';

test('every listed content type matches, ignoring parameters and case', () => {
  for (const mime of ['application/vnd.apple.pkpass', 'application/vnd.apple.pkpasses', 'application/x-pkpass',
    'application/vnd.apple.order', 'application/vnd.apple.finance.order', 'application/vnd.espass-espass+zip',
    'Application/VND.Apple.PKPass; charset=binary']) {
    assert.ok(isPassDownload({ mime, url: 'https://example.com/download?id=1' }), mime);
  }
});

test('generic content types never match alone', () => {
  for (const mime of ['application/zip', 'application/octet-stream', 'application/json', '', undefined]) {
    assert.ok(!isPassDownload({ mime, url: 'https://example.com/download', filename: '/home/u/a.zip' }), String(mime));
  }
  assert.ok(!isPassDownload());
});

test('URL path endings match, ignoring case, query and fragment', () => {
  for (const ending of ['pkpass', 'pkpasses', 'order', 'espass', 'PkPass']) {
    assert.ok(isPassFileUrl(`https://example.com/a/ticket.${ending}?token=1#x`), ending);
  }
  assert.ok(isPassFileUrl('http://example.com/ticket%2Epkpass'));
  for (const url of ['https://example.com/?file=a.pkpass', 'https://example.com/#a.pkpass',
    'https://example.com/a.pkpass/view', 'https://example.com/a.pkpass.html', 'https://a.order/', 'https://example.com/order',
    'data:text/plain,a.pkpass', 'blob:https://example.com/a.pkpass', 'not a url', '']) {
    assert.ok(!isPassFileUrl(url), url);
  }
});

test('final URL and filename count as well', () => {
  assert.ok(isPassDownload({ url: 'https://example.com/get', finalUrl: 'https://cdn.example.com/a.pkpass' }));
  assert.ok(isPassDownload({ url: 'blob:https://example.com/1', filename: 'C:\\Users\\u\\Ticket.PKPASS' }));
  assert.ok(isPassDownload({ url: 'https://example.com/get', filename: '/home/u/Downloads/a.espass' }));
  assert.ok(!isPassDownload({ url: 'https://example.com/get', filename: '/home/u/x.pkpass/readme.txt' }));
});

test('base names drop directories and characters that disguise a name', () => {
  assert.equal(baseName('/home/someone/Downloads/a.pkpass'), 'a.pkpass');
  assert.equal(baseName('C:\\temp\\a.pkpass'), 'a.pkpass');
  assert.equal(baseName('a\u202Egnp\u0000.pkpass'), 'agnp.pkpass');
  for (const path of ['', '/', '..', undefined]) assert.equal(baseName(path), null);
});

test('filenames come from Content-Disposition, else from the URL', () => {
  const url = 'https://example.com/path/from%20url.pkpass?x=1';
  assert.equal(filenameFrom('attachment; filename="My Ticket.pkpass"', url), 'My Ticket.pkpass');
  assert.equal(filenameFrom('attachment; filename=plain.pkpass; size=3', url), 'plain.pkpass');
  assert.equal(filenameFrom('attachment; filename="a \\"b\\".pkpass"', url), 'a "b".pkpass');
  assert.equal(filenameFrom("attachment; filename=\"x.pkpass\"; filename*=UTF-8''Z%C3%BCrich.pkpass", url), 'Zürich.pkpass');
  assert.equal(filenameFrom('attachment; filename="../../etc/a.pkpass"', url), 'a.pkpass');
  assert.equal(filenameFrom("attachment; filename*=ISO-8859-1''%FC.pkpass", url), 'from url.pkpass');
  assert.equal(filenameFrom(null, url), 'from url.pkpass');
  assert.equal(filenameFrom('inline', 'https://example.com/'), null);
  assert.equal(filenameFrom(null, 'data:application/zip;base64,AAAA'), null);
});

test('only ZIP signatures look like a pass', () => {
  assert.ok(looksLikeZip(new Uint8Array([0x50, 0x4b, 0x03, 0x04, 0])));
  assert.ok(!looksLikeZip(new TextEncoder().encode('<!doctype html>')));
  assert.ok(!looksLikeZip(new Uint8Array([0x50, 0x4b])));
});

test('answers to a navigation are passes only if they would not show a page', () => {
  const url = 'https://a.example/x.pkpass';
  const pass = 'application/vnd.apple.pkpass';
  assert.equal(isPassResponse({ status: 200, type: pass, disposition: '', url: 'https://a.example/get' }), true);
  assert.equal(isPassResponse({ status: 200, type: 'application/octet-stream', disposition: '', url }), true);
  assert.equal(isPassResponse({ status: 200, type: '', disposition: 'attachment; filename="x.pkpass"', url: 'https://a.example/' }), true);
  assert.equal(isPassResponse({ status: 200, type: 'text/html; charset=utf-8', disposition: '', url }), false, 'a sign-in page');
  assert.equal(isPassResponse({ status: 302, type: pass, disposition: '', url }), false);
  assert.equal(isPassResponse({ status: 200, type: 'application/zip', disposition: '', url: 'https://a.example/x.zip' }), false);
});
