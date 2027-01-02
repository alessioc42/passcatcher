import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { test } from 'node:test';
import { colour, isDark, summarize } from '../lib/summary.js';

const fixture = (name) => new Uint8Array(readFileSync(new URL(`../../src/test/resources/fixtures/${name}`, import.meta.url)));
const EMPTY = { title: null, issuer: null, date: null, expires: null, colour: null, logo: null, code: null, fields: [], details: [], count: 1 };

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

const labelled = (entries) => entries.map(({ label, value }) => `${label}=${value}`);

test('a few short fields go on the card, the rest into the details', async () => {
  const field = (label, value, more) => ({ key: label, label, value, ...more });
  const { fields, details, title } = await pass({
    eventTicket: {
      primaryFields: [field('Event', 'Concert')],
      headerFields: [field('Gate', 'B')],
      secondaryFields: [field('Seat', 12), field('Note', 'x'.repeat(40)), field('', 'no label')],
      auxiliaryFields: [field('Row', '3'), field('Block', 'C'), field('Extra', 'D')],
      backFields: [field('Terms', 'One\r\ntwo\u202e'), field('Site', undefined, { attributedValue: '<a href="https://evil.example">Shop &amp; more</a>' }), field('Empty', ''), null, 'x'],
    },
  });
  assert.equal(title, 'Concert');
  assert.deepEqual(labelled(fields), ['Gate=B', 'Seat=12', 'Row=3', 'Block=C']);
  assert.deepEqual(labelled(details), [`Note=${'x'.repeat(40)}`, '=no label', 'Extra=D', 'Terms=One\ntwo', 'Site=Shop & more']);
  const many = await pass({ generic: { backFields: Array.from({ length: 100 }, () => field('a', 'y'.repeat(5000))) } });
  assert.deepEqual([many.details.length, many.details[0].value.length], [60, 4000]);
  assert.deepEqual((await pass({ generic: { primaryFields: 'x', backFields: { a: 1 } } })).fields, []);
});

test('a field with the content of the code is not on the card, where the code is hidden', async () => {
  const { fields, details, code } = await pass({
    generic: { secondaryFields: [{ label: 'Ticket', value: 'No. 4711-0815' }, { label: 'Seat', value: '1' }] },
    barcode: { format: 'PKBarcodeFormatQR', message: '4711-0815' },
  });
  assert.equal(code.caption, '4711-0815');
  assert.deepEqual([labelled(fields), labelled(details)], [['Seat=1'], ['Ticket=No. 4711-0815']]);
});

test('dates and amounts are written for people', async () => {
  const value = async (field, language = 'en-US') => (await summarize(zip({
    'pass.json': JSON.stringify({ generic: { secondaryFields: [{ label: 'x', ...field }] } }) }), [language])).fields[0].value.replace(/\s/g, ' ');
  const dates = { dateStyle: 'PKDateStyleMedium', timeStyle: 'PKDateStyleNone' };
  assert.equal(await value({ value: '2027-01-14T23:30:00-08:00', ...dates }), 'Jan 14, 2027');
  assert.equal(await value({ value: '2027-01-14', ...dates }, 'de'), '14.01.2027');
  assert.equal(await value({ value: '2027-01-14T09:38:00+05:00', timeStyle: 'PKDateStyleShort', ignoresTimeZone: true }), '9:38 AM');
  assert.equal(await value({ value: 'soon', ...dates }), 'soon');
  assert.equal(await value({ value: 12.5, currencyCode: 'EUR' }), '€12.50');
  assert.equal(await value({ value: 12.5, currencyCode: '?' }), '12.5');
  assert.equal(await value({ value: 0.25, numberStyle: 'PKNumberStylePercent' }), '25%');
  assert.equal(await value({ value: 2026 }), '2026');
});

test('texts of the pass come in the language of the browser, or in English', async () => {
  const utf16 = Buffer.concat([Buffer.from([0xff, 0xfe]), Buffer.from('"seat_label" = "Platz";\n/* x */\n"title" = "Gro\\"ß";', 'utf16le')]);
  const file = zip({
    'pass.json': JSON.stringify({ description: 'title', generic: { secondaryFields: [{ label: 'seat_label', value: '1' }] } }),
    'de.lproj/pass.strings': utf16,
    'EN.lproj/pass.strings': '"seat_label" = "Seat";\n"title"="Big";',
  });
  const read = async (...languages) => {
    const { title, fields } = await summarize(file, languages);
    return [title, fields[0].label];
  };
  assert.deepEqual(await read('de-AT', 'en'), ['Gro"ß', 'Platz']);
  assert.deepEqual(await read('fr'), ['Big', 'Seat']);
});

test('the first code that can be drawn is taken', async () => {
  const code = async (...barcodes) => (await pass({ barcodes })).code;
  const aztec = { format: 'PKBarcodeFormatAztec', message: 'A' };
  const qr = { format: 'PKBarcodeFormatQR', message: 'Q', altText: 'Member 1' };
  const drawn = await code(aztec, qr);
  assert.deepEqual([drawn.rows.length, drawn.linear, drawn.caption], [21, false, 'Member 1']);
  assert.deepEqual(await code(aztec), { name: 'Aztec' });
  assert.deepEqual(await code({ format: 'PKBarcodeFormatPDF417', message: 'x' }), { name: 'PDF417' });
  assert.deepEqual(await code({ format: '<b>', message: 'x' }), { name: null });
  assert.deepEqual(await code({ ...qr, message: 'x'.repeat(5000) }), { name: 'QR' });
  assert.deepEqual(await code({ ...qr, message: '東京', messageEncoding: 'iso-8859-1' }), { name: 'QR' });
  assert.deepEqual(await code({ format: 'PKBarcodeFormatCode128', message: 'x'.repeat(60) }), { name: 'Code 128' });
  assert.equal(await code({ ...qr, message: '' }), null);
  assert.equal(await code(), null);
  assert.equal((await code({ ...qr, altText: undefined, message: 'x'.repeat(200) })).caption, null);
});

test('a file with several passes shows no code, and espass works as well', async () => {
  const bundle = await summarize(fixture('sample_bundle.pkpasses'));
  assert.deepEqual([bundle.code, bundle.fields, bundle.details], [null, [], []]);
  const train = await summarize(fixture('sample_train.espass'));
  assert.deepEqual([labelled(train.fields), train.code], [['Coach=24', 'Seat=61'], { name: 'Aztec' }]);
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

test('files made to keep the browser busy end soon', async () => {
  const bundle = zip({ 'a.pkpass': zip({ 'b.pkpass': zip({ 'pass.json': '{"description":"deep"}' }) }) });
  assert.equal((await summarize(bundle)).title, null, 'a bundle in a bundle is not opened');
  const start = Date.now();
  await pass({ description: 'x' }, { 'en.lproj/pass.strings': '\n'.repeat(200_000) });
  assert.ok(Date.now() - start < 2000, 'many empty lines');
});
