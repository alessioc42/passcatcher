import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { test } from 'node:test';
import { colour, isDark, summarize } from '../lib/summary.js';

const fixture = (name) => new Uint8Array(readFileSync(new URL(`../../src/test/resources/fixtures/${name}`, import.meta.url)));
const EMPTY = { title: null, issuer: null, date: null, colour: null, logo: null, count: 1 };

/** An uncompressed ZIP. `claim` replaces the size that its directory states. */
function zip(files) {
  const parts = [];
  const directory = [];
  let offset = 0;
  for (const [name, content] of Object.entries(files)) {
    const title = Buffer.from(name);
    const data = Buffer.from(content);
    const local = Buffer.alloc(30);
    local.writeUInt32LE(0x04034b50, 0);
    local.writeUInt16LE(title.length, 26);
    const entry = Buffer.alloc(46);
    entry.writeUInt32LE(0x02014b50, 0);
    entry.writeUInt32LE(data.length, 20);
    entry.writeUInt32LE(data.length, 24);
    entry.writeUInt16LE(title.length, 28);
    entry.writeUInt32LE(offset, 42);
    parts.push(local, title, data);
    directory.push(entry, title);
    offset += 30 + title.length + data.length;
  }
  const list = Buffer.concat(directory);
  const end = Buffer.alloc(22);
  end.writeUInt32LE(0x06054b50, 0);
  end.writeUInt16LE(Object.keys(files).length, 10);
  end.writeUInt32LE(list.length, 12);
  end.writeUInt32LE(offset, 16);
  return new Uint8Array(Buffer.concat([...parts, list, end]));
}
const pass = (content, more = {}) => summarize(zip({ 'pass.json': JSON.stringify(content), ...more }));

test('every kind of pass file has a title', async () => {
  const event = await summarize(fixture('sample_event_ticket.pkpass'));
  assert.deepEqual([event.title, event.issuer, event.colour], ['Winter Synth Live', 'Example Arena', '#121826']);
  assert.ok(event.date instanceof Date);
  const bundle = await summarize(fixture('sample_bundle.pkpasses'));
  assert.deepEqual([bundle.title, bundle.count], ['Bundle Ticket 1', 2]);
  assert.equal((await summarize(fixture('sample_train.espass'))).title, 'Berlin to Munich ICE');
  assert.equal((await summarize(fixture('sample_apple.order'))).title, 'Example Store');
});

test('the title is for people', async () => {
  const fields = (...values) => ({ primaryFields: values.map((value) => ({ value })) });
  assert.equal((await pass({ boardingPass: fields('MUC', 'BER') })).title, 'MUC → BER');
  assert.equal((await pass({ eventTicket: fields('event_name'), description: 'Concert' })).title, 'Concert');
  assert.equal((await pass({ storeCard: fields(12.5), description: 'Coffee card' })).title, 'Coffee card');
  assert.equal((await pass({ description: `a\u202e\n${'x'.repeat(500)}` })).title.length, 120);
  assert.equal((await pass({ description: { evil: 1 }, eventTicket: { primaryFields: 'x' } })).title, null);
});

test('images are only taken if they are small PNGs', async () => {
  const png = (width, height) => {
    const image = Buffer.alloc(40);
    image.set([0x89, 0x50, 0x4e, 0x47]);
    image.writeUInt32BE(width, 16);
    image.writeUInt32BE(height, 20);
    return image;
  };
  assert.equal((await pass({}, { 'logo.png': png(160, 50) })).logo.length, 40);
  assert.equal((await pass({}, { 'logo.png': png(60_000, 60_000) })).logo, null);
  assert.equal((await pass({}, { 'logo.png': '<svg onload=alert(1)>aaaaaaaaaaaaaaaaaaaaaaa' })).logo, null);
});

test('broken and oversized files are no error', async () => {
  const whole = fixture('sample_event_ticket.pkpass');
  for (const bytes of [new Uint8Array(4), whole.slice(0, 200), whole.slice(200), zip({ 'pass.json': 'no json' }), zip({}),
    zip({ 'pass.json': `{"description":"${'x'.repeat(1024 * 1024)}"}` })]) {
    assert.deepEqual(await summarize(bytes), EMPTY);
  }
});

test('colours are never passed on as text', () => {
  assert.equal(colour('rgb(18, 24,38)'), '#121826');
  assert.equal(colour('#CC0000'), '#cc0000');
  for (const value of ['rgb(300,0,0)', 'url(https://a.example)', 'red', '#fff', null, undefined, {}]) assert.equal(colour(value), null);
  assert.deepEqual(['#121826', '#cc0000', '#ffffff', '#ffcc00'].map(isDark), [true, true, false, false]);
});
