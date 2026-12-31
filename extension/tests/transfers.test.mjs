import assert from 'node:assert/strict';
import { afterEach, mock, test } from 'node:test';
import { KEEP_MILLIS, Transfers } from '../lib/transfers.js';
import { CompanionError } from '../lib/protocol.js';

const ZIP = new Uint8Array([0x50, 0x4b, 3, 4, 9]);
const PASS = { kind: 'file', url: 'https://shop.example/a.pkpass?secret=1', filename: 'a.pkpass', downloaded: true };
const flush = async () => { for (let i = 0; i < 20; i += 1) await Promise.resolve(); };

const rigs = [];
afterEach(() => {
  for (const { transfers } of rigs.splice(0)) for (const { id } of transfers.snapshot().items) transfers.remove(id);
});

/** `answers` are returned by send one after another, the last one again and again. */
function setup({ answers = ['received'], access = true, phones = ['one'] } = {}) {
  const rig = { sent: [], fetched: [], read: [], phones: phones.map((id) => ({ id, name: id, address: `${id}:1`, key: {}, createdAt: 1 })), access, expired: 0 };
  rig.transfers = new Transfers({
    send: async (what) => {
      rig.sent.push(what);
      const answer = answers.length > 1 ? answers.shift() : answers[0];
      if (answer instanceof Error) throw answer;
      return answer === 'hang' ? new Promise(() => {}) : answer;
    },
    fetchPass: async (url, { signal }) => {
      rig.fetched.push(url);
      if (rig.fetching) await rig.fetching;
      signal.throwIfAborted();
      if (rig.fetchError) throw Object.assign(new Error(), { reason: rig.fetchError });
      return { bytes: ZIP, filename: null };
    },
    readDownload: async (id) => {
      rig.read.push(id);
      if (rig.readError) throw Object.assign(new Error(), { reason: rig.readError });
      return { bytes: ZIP, filename: null };
    },
    listPhones: async () => rig.phones,
    hasAccess: async () => rig.access,
    changed: () => {},
    expired: () => { rig.expired += 1; },
  });
  rig.item = (id) => rig.transfers.snapshot().items.find((item) => item.id === id);
  rig.states = () => rig.transfers.snapshot().items.map((item) => `${item.state} ${item.reason}`.trim());
  rigs.push(rig);
  return rig;
}

test('fetches once after access and sends to the newest phone', async () => {
  const rig = setup({ phones: ['one', 'two'], access: false });
  await rig.transfers.loadPhones();
  const id = rig.transfers.add(PASS);
  assert.deepEqual([rig.item(id).state, rig.item(id).origin, rig.item(id).host], ['idle', 'https://shop.example/*', 'shop.example']);
  assert.ok(!JSON.stringify(rig.transfers.snapshot()).includes('secret'), 'windows never see the link');

  await rig.transfers.start(id);
  assert.equal(rig.item(id).state, 'asking');
  assert.deepEqual(rig.fetched, []);
  rig.access = true;
  // The window and the browser may both report the answer.
  await Promise.all([rig.transfers.accessGranted(), rig.transfers.accessGranted()]);
  await flush();
  assert.equal(rig.item(id).state, 'sent');
  assert.equal(rig.fetched.length, 1);
  assert.deepEqual(rig.sent.map((what) => [what.address, what.bytes, what.filename]), [['two:1', ZIP, 'a.pkpass']]);

  rig.transfers.again(id);
  await flush();
  assert.equal(rig.fetched.length, 1);
  assert.notEqual(rig.sent[0].transferId, rig.sent[1].transferId, 'the phone would ignore the old one');
});

test('refused access and failed downloads ask for the file', async () => {
  const rig = setup({ access: false });
  await rig.transfers.loadPhones();
  const id = rig.transfers.add(PASS);
  await rig.transfers.start(id);
  rig.transfers.accessDenied('https://other.example/*');
  assert.deepEqual(rig.states(), ['asking']);
  rig.transfers.accessDenied('https://shop.example/*');
  assert.deepEqual(rig.states(), ['pick denied']);
  assert.ok(rig.item(id).origin, 'can be asked again');

  // Chromium closes the popup for the question, so nobody reports a no. The file must still be accepted.
  const unanswered = setup({ access: false });
  await unanswered.transfers.loadPhones();
  const other = unanswered.transfers.add(PASS);
  await unanswered.transfers.start(other);
  assert.equal(unanswered.transfers.addFile(other, ZIP, 'chosen.pkpass'), other);
  assert.deepEqual(unanswered.states(), ['idle']);

  rig.access = true;
  rig.fetchError = 'not_zip';
  await rig.transfers.start(id);
  assert.deepEqual(rig.states(), ['pick not_zip']);
  await rig.transfers.start(id);
  assert.equal(rig.fetched.length, 1, 'a link may work only once');

  assert.equal(rig.transfers.addFile(id, new Uint8Array([1, 2, 3, 4]), 'x'), null);
  assert.equal(rig.transfers.addFile(id, ZIP, 'b.pkpass'), id);
  assert.deepEqual([rig.states()[0], rig.item(id).ready], ['idle', true]);
  await rig.transfers.start(id);
  await flush();
  assert.equal(rig.sent[0].filename, 'b.pkpass');
});

test('waits, retries with the same id and stops on cancel', async (context) => {
  mock.timers.enable({ apis: ['setTimeout'] });
  context.after(() => mock.timers.reset());
  const rig = setup({ answers: [new CompanionError('unreachable'), new CompanionError('busy'), 'received'] });
  await rig.transfers.loadPhones();
  const id = rig.transfers.add({ kind: 'text', text: 'https://pay.example/x' });
  await rig.transfers.start(id);
  await flush();
  assert.deepEqual(rig.states(), ['waiting unreachable']);
  mock.timers.tick(2000);
  await flush();
  assert.deepEqual(rig.states(), ['waiting busy']);
  mock.timers.tick(2000);
  await flush();
  assert.deepEqual(rig.states(), ['sent']);
  assert.equal(new Set(rig.sent.map((what) => what.transferId)).size, 1);

  const hanging = setup({ answers: ['hang'] });
  await hanging.transfers.loadPhones();
  const other = hanging.transfers.add({ kind: 'text', text: 'x' });
  await hanging.transfers.start(other);
  hanging.transfers.cancel(other);
  assert.equal(hanging.sent[0].signal.aborted, true);
  assert.deepEqual(hanging.states(), ['idle cancelled']);
  mock.timers.tick(10_000);
  await flush();
  assert.equal(hanging.sent.length, 1);
});

test('cancel during a download sends nothing', async () => {
  const rig = setup();
  await rig.transfers.loadPhones();
  let finish;
  rig.fetching = new Promise((resolve) => { finish = resolve; });
  const id = rig.transfers.add(PASS);
  const started = rig.transfers.start(id);
  await flush();
  assert.equal(rig.item(id).state, 'fetching');
  rig.transfers.cancel(id);
  finish();
  await started;
  assert.deepEqual(rig.states(), ['idle cancelled']);
  assert.equal(rig.sent.length, 0);
});

test('a waiting pass never moves to another phone by itself', async (context) => {
  mock.timers.enable({ apis: ['setTimeout'] });
  context.after(() => mock.timers.reset());
  const rig = setup({ answers: [new CompanionError('unreachable')] });
  await rig.transfers.loadPhones();
  const waiting = rig.transfers.add({ kind: 'text', text: 'x' });
  await rig.transfers.start(waiting);
  await flush();
  const idle = rig.transfers.add({ kind: 'text', text: 'y' });
  rig.phones = [...rig.phones, { id: 'two', name: 'two', address: 'two:1', key: {}, createdAt: 2 }];
  await rig.transfers.loadPhones(true);
  assert.deepEqual([rig.item(waiting).phoneId, rig.item(idle).phoneId], ['one', 'two']);

  rig.phones = rig.phones.slice(1);
  await rig.transfers.loadPhones();
  assert.deepEqual(rig.states(), ['idle', 'idle']);
  mock.timers.tick(10_000);
  await flush();
  assert.ok(rig.sent.every((what) => what.address === 'one:1'));

  await rig.transfers.start(waiting);
  await flush();
  assert.equal(rig.sent.at(-1).address, 'two:1', 'only after another click');
});

test('another phone can be chosen while fetching and waiting, not while uploading', async (context) => {
  mock.timers.enable({ apis: ['setTimeout'] });
  context.after(() => mock.timers.reset());
  const rig = setup({ phones: ['one', 'two'], answers: ['hang'] });
  await rig.transfers.loadPhones();
  let finish;
  rig.fetching = new Promise((resolve) => { finish = resolve; });
  const id = rig.transfers.add(PASS);
  const started = rig.transfers.start(id, 'one');
  await flush();
  rig.transfers.choosePhone(id, 'two');
  assert.deepEqual(rig.states(), ['fetching']);
  assert.equal(rig.sent.length, 0);
  finish();
  await started;
  assert.deepEqual([rig.sent.length, rig.sent[0].address, rig.sent[0].bytes], [1, 'two:1', ZIP]);
  rig.transfers.choosePhone(id, 'one');
  assert.equal(rig.item(id).phoneId, 'two');
  rig.transfers.cancel(id);

  const waiting = setup({ phones: ['one', 'two'], answers: [new CompanionError('unreachable'), 'hang', 'hang', 'received'] });
  await waiting.transfers.loadPhones();
  const text = waiting.transfers.add({ kind: 'text', text: 'x' });
  await waiting.transfers.start(text, 'one');
  await flush();
  waiting.phones = waiting.phones.map((phone) => ({ ...phone, address: phone.address.replace(':1', ':2') }));
  await waiting.transfers.loadPhones(); // A try at the new address that hangs.
  waiting.phones = waiting.phones.map((phone) => ({ ...phone, address: phone.address.replace(':2', ':3') }));
  await waiting.transfers.loadPhones();
  waiting.transfers.choosePhone(text, 'two');
  await flush();
  assert.deepEqual(waiting.sent.map((what) => what.address), ['one:1', 'one:2', 'one:3', 'two:3']);
  assert.deepEqual(waiting.sent.slice(1).map((what) => what.signal.aborted), [true, true, false]);
  assert.equal(waiting.sent[0].transferId, waiting.sent[2].transferId);
  assert.notEqual(waiting.sent[2].transferId, waiting.sent[3].transferId);
  assert.deepEqual(waiting.states(), ['sent']);

  // Its phone is gone: "Send again" does not silently pick the other one, and a new file is a new pass.
  waiting.phones = waiting.phones.slice(0, 1);
  await waiting.transfers.loadPhones();
  waiting.transfers.again(text);
  assert.deepEqual(waiting.states(), ['idle']);
  assert.equal(waiting.sent.length, 4);
  waiting.transfers.remove(text);
});

test('what was sent expires quietly and is not replaced by the next file', async (context) => {
  mock.timers.enable({ apis: ['setTimeout'] });
  context.after(() => mock.timers.reset());
  const rig = setup({ answers: ['received'] });
  await rig.transfers.loadPhones();
  const first = rig.transfers.addFile(null, ZIP, 'a.pkpass');
  await rig.transfers.start(first);
  await flush();
  assert.equal(rig.transfers.unsent, 0);
  mock.timers.tick(KEEP_MILLIS);
  assert.deepEqual([rig.transfers.size, rig.expired], [0, 0]);
  const second = rig.transfers.addFile(null, ZIP, 'b.pkpass');
  await rig.transfers.start(second);
  await flush();
  assert.notEqual(rig.transfers.addFile(second, ZIP, 'c.pkpass'), second);
});

test('an error belongs to one phone: with another one it is a new transfer', async () => {
  for (const change of ['choose', 'remove', 'pair']) {
    const rig = setup({ phones: ['one', 'two'], answers: ['unsupported', 'received'] });
    await rig.transfers.loadPhones();
    const id = rig.transfers.add({ kind: 'text', text: 'x' });
    await rig.transfers.start(id, 'one');
    await flush();
    assert.deepEqual(rig.states(), ['error unsupported']);
    if (change === 'choose') rig.transfers.choosePhone(id, 'two');
    if (change === 'remove') rig.phones = rig.phones.slice(1);
    await rig.transfers.loadPhones(change === 'pair');
    assert.deepEqual([rig.states(), rig.item(id).phoneId], [['idle'], 'two'], change);
    rig.transfers.retry(id);
    assert.equal(rig.sent.length, 1);
    await rig.transfers.start(id, 'two');
    await flush();
    assert.equal(rig.sent[1].address, 'two:1');
    assert.notEqual(rig.sent[0].transferId, rig.sent[1].transferId);
  }
});

test('a corrected address is tried at once', async () => {
  const rig = setup({ answers: [new CompanionError('unreachable'), 'received'] });
  await rig.transfers.loadPhones();
  const id = rig.transfers.add({ kind: 'text', text: 'x' });
  await rig.transfers.start(id);
  await flush();
  rig.phones = [{ ...rig.phones[0], address: 'new:1' }];
  await rig.transfers.loadPhones();
  await flush();
  assert.equal(rig.item(id).state, 'sent');
  assert.equal(rig.sent[1].address, 'new:1');
});

test('errors stop, and retry keeps the transfer id', async () => {
  const rig = setup({ answers: [new CompanionError('unrecognized'), 'received'] });
  await rig.transfers.loadPhones();
  const id = rig.transfers.add({ kind: 'text', text: 'x' });
  await rig.transfers.start(id);
  await flush();
  assert.deepEqual(rig.states(), ['error unrecognized']);
  rig.transfers.retry(id);
  await flush();
  assert.equal(rig.sent[0].transferId, rig.sent[1].transferId);
  assert.deepEqual(rig.states(), ['sent']);
  const next = rig.transfers.add({ kind: 'text', text: 'y' });
  assert.deepEqual(rig.transfers.snapshot().items.map((item) => item.id), [next], 'what was sent makes room');
});

test('everything is dropped after 15 minutes, and the list is limited', async (context) => {
  mock.timers.enable({ apis: ['setTimeout'] });
  context.after(() => mock.timers.reset());
  const rig = setup({ answers: [new CompanionError('unreachable')] });
  await rig.transfers.loadPhones();
  const waiting = rig.transfers.add({ kind: 'text', text: 'x' });
  await rig.transfers.start(waiting);
  await flush();
  for (let i = 0; i < 15; i += 1) rig.transfers.add(PASS);
  assert.equal(rig.transfers.size, 10);
  assert.ok(rig.item(waiting), 'a transfer in progress stays');
  mock.timers.tick(KEEP_MILLIS);
  await flush();
  assert.equal(rig.transfers.size, 0);
  assert.equal(rig.expired, 10);
  const count = rig.sent.length;
  mock.timers.tick(60_000);
  await flush();
  assert.equal(rig.sent.length, count);
});

test('nothing starts without a phone', async () => {
  const rig = setup({ phones: [] });
  await rig.transfers.loadPhones();
  const id = rig.transfers.add(PASS);
  await rig.transfers.start(id);
  assert.deepEqual([rig.states(), rig.fetched, rig.sent], [['idle'], [], []]);
});

test('a finished download is read from disk without asking the site', async () => {
  const rig = setup({ access: false });
  await rig.transfers.loadPhones();
  const id = rig.transfers.add({ ...PASS, download: 7 });
  assert.deepEqual([rig.item(id).ready, rig.item(id).origin, rig.item(id).host], [true, null, 'shop.example']);
  await rig.transfers.start(id);
  await flush();
  assert.deepEqual([rig.states(), rig.read, rig.fetched], [['sent'], [7], []]);
});

test('if the file is gone the site is next, but not if the file is no pass', async () => {
  const rig = setup();
  await rig.transfers.loadPhones();
  rig.readError = 'fetch';
  const id = rig.transfers.add({ ...PASS, download: 7 });
  await rig.transfers.start(id);
  assert.deepEqual([rig.states(), rig.item(id).origin, rig.fetched], [['idle'], 'https://shop.example/*', []]);
  await rig.transfers.start(id);
  await flush();
  assert.deepEqual([rig.states(), rig.read.length, rig.fetched.length], [['sent'], 1, 1]);

  const unknown = rig.transfers.add({ ...PASS, url: null, download: 8 });
  await rig.transfers.start(unknown);
  assert.equal(rig.item(unknown).state, 'pick');

  rig.readError = 'not_zip';
  const wrong = rig.transfers.add({ ...PASS, download: 9 });
  await rig.transfers.start(wrong);
  assert.deepEqual([rig.item(wrong).state, rig.item(wrong).reason, rig.item(wrong).origin], ['pick', 'not_zip', null]);
});

test('a file made by a page belongs to the site of that page', async () => {
  const rig = setup();
  const id = rig.transfers.add({ ...PASS, url: 'blob:https://shop.example:8443/1' });
  assert.deepEqual([rig.item(id).host, rig.item(id).origin, rig.item(id).ready], ['shop.example', 'https://shop.example/*', false]);
});

test('a file inside its own URL needs no access', async () => {
  const rig = setup({ access: false });
  await rig.transfers.loadPhones();
  const url = 'data:application/octet-stream;base64,UEsDBA==';
  const id = rig.transfers.add({ ...PASS, url });
  assert.deepEqual([rig.item(id).ready, rig.item(id).origin, rig.item(id).state], [true, null, 'idle']);
  await rig.transfers.start(id);
  await flush();
  assert.deepEqual([rig.states(), rig.fetched], [['sent'], [url]]);
});
