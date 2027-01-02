import assert from 'node:assert/strict';
import { afterEach, test } from 'node:test';
import { fetchPass } from '../lib/fetchpass.js';

const realFetch = globalThis.fetch;
afterEach(() => { globalThis.fetch = realFetch; });

const ZIP = new Uint8Array([0x50, 0x4b, 0x03, 0x04, 1, 2, 3]);
let calls;
function serve(make) {
  calls = [];
  globalThis.fetch = async (url, options) => {
    calls.push({ url, options });
    return make();
  };
}
const fails = (reason) => (error) => error.name === 'PassFileError' && error.reason === reason;
const get = (maxBytes = 100) => fetchPass('https://example.com/a', { maxBytes });

test('returns the bytes and the server filename, fetching once with cookies', async () => {
  serve(() => new Response(ZIP, { headers: { 'content-disposition': 'attachment; filename="t.pkpass"' } }));
  assert.deepEqual(await get(), { bytes: ZIP, filename: 't.pkpass' });
  assert.equal(calls.length, 1);
  assert.equal(calls[0].options.credentials, 'include');
  assert.equal(calls[0].options.cache, 'no-store');
});

test('rejects error statuses, network errors, pages and large files', async () => {
  serve(() => new Response(ZIP, { status: 403 }));
  await assert.rejects(get(), fails('fetch'));
  serve(() => { throw new TypeError('CORS'); });
  await assert.rejects(get(), fails('fetch'));
  serve(() => new Response('<html>Sign in</html>'));
  await assert.rejects(get(), fails('not_zip'));
  serve(() => new Response(ZIP, { headers: { 'content-length': '101' } }));
  await assert.rejects(get(), fails('too_large'));
  assert.equal(calls.length, 1);
});

test('stops reading a stream that grows past the limit', async () => {
  let pulled = 0;
  let cancelled = false;
  serve(() => new Response(new ReadableStream({
    pull(controller) { pulled += 1; controller.enqueue(new Uint8Array(40)); },
    cancel() { cancelled = true; },
  })));
  await assert.rejects(get(), fails('too_large'));
  assert.ok(cancelled);
  assert.ok(pulled < 10);
});
