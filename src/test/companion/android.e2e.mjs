// The shipped protocol.js against the installed development app on an emulator, including its UI.
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { after, before, test } from 'node:test';
import { PACKAGE, PHONE, adb, newCode, openReceiver, prepare, see, shell, tap } from './adb.mjs';
import * as pcc from '../../../extension/lib/protocol.js';

const realFetch = globalThis.fetch;
globalThis.fetch = (url, init) => realFetch(url, { ...init, headers: { ...init.headers, Origin: 'chrome-extension://e2e' } });

const fixture = (name) => readFileSync(new URL(`../resources/fixtures/${name}`, import.meta.url));
const browser = `E2E ${process.pid}`;
const reason = (r) => (e) => e instanceof pcc.CompanionError && e.reason === r;
const texts = (node) => node.all.map((n) => n.text).filter(Boolean);
let key;
const sendFile = (name, id = pcc.newTransferId()) =>
  pcc.send({ address: PHONE, key, transferId: id, bytes: new Uint8Array(fixture(name)), filename: name });

before(prepare);
after(() => shell('settings put system user_rotation 0; settings put system accelerometer_rotation 1'));

test('pair with the code on screen', async () => {
  await openReceiver();
  const code = await newCode();
  const result = await pcc.pair({ address: PHONE, code: pcc.normalizeCode(code), browserName: browser });
  assert.equal(result.result, 'paired');
  assert.ok(result.phoneName.length > 0);
  key = result.key;
  await see(new RegExp(`^${browser} is paired\\.$`));
  await assert.rejects(pcc.pair({ address: PHONE, code: pcc.normalizeCode(code), browserName: 'again' }), reason('unrecognized'));
});

test('received pass waits for consent and survives rotation and leaving the app', async () => {
  assert.equal(await sendFile('sample_event_ticket.pkpass'), 'received');
  const shown = texts(await see(/^Import this pass\?$/));
  assert.ok(shown.includes(`Sent by ${browser}`), shown.join('|'));
  assert.ok(shown.some((t) => t.startsWith('Issuer: ')), shown.join('|'));
  const json = JSON.parse(await zipEntry('sample_event_ticket.pkpass', 'pass.json'));
  const barcode = (json.barcodes?.[0] ?? json.barcode).message;
  assert.ok(shown.includes(json.description), shown.join('|'));
  assert.ok(!shown.some((t) => t.includes(barcode) || t.includes(json.serialNumber)), 'nothing sensitive on screen');
  assert.match(await shell('dumpsys window windows'), /SECURE/, 'screenshots are blocked');
  await assert.rejects(sendFile('generic_github.pkpass'), reason('unreachable'), 'not listening while a pass waits');

  await shell('settings put system accelerometer_rotation 0; settings put system user_rotation 1');
  await see(/^Import this pass\?$/);
  await shell('settings put system user_rotation 0');
  await see(/^Import this pass\?$/);
  await shell('input keyevent KEYCODE_HOME');
  await shell(`am start -W -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n ${PACKAGE}/dev.alessioc42.passcatcher.MainActivity`);
  await tap(/^Import$/);
  await see(new RegExp(json.description));
  assert.match(await shell('dumpsys activity activities | grep -m1 topResumedActivity'), /PassDetailActivity/, 'details opened');
});

test('declined link is not imported and the phone keeps listening', async () => {
  await shell('input keyevent KEYCODE_BACK');
  await openReceiver();
  const text = fixture('google_wallet_event.url').toString();
  assert.equal(await pcc.send({ address: PHONE, key, transferId: pcc.newTransferId(), text }), 'received');
  await tap(/^Decline$/);
  await see(/^Waiting for a pass/);
  assert.equal(await sendFile('sample_bundle.pkpasses'), 'received');
  assert.ok(texts(await see(/^Import this pass\?$/)).some((t) => /^\d+ passes$/.test(t)), 'bundle count');
  await tap(/^Decline$/);
  await see(/^Waiting for a pass/);
});

test('does not listen in the background', async () => {
  await shell('input keyevent KEYCODE_HOME');
  await new Promise((r) => setTimeout(r, 1500));
  await assert.rejects(sendFile('generic_github.pkpass'), reason('unreachable'));
  await openReceiver();
});

test('pairing survives a restart of the app, unreadable files are reported', async () => {
  await shell(`am force-stop ${PACKAGE}`);
  await openReceiver();
  const junk = Buffer.from('504b0304000000000000', 'hex');
  assert.equal(await pcc.send({ address: PHONE, key, transferId: pcc.newTransferId(), bytes: new Uint8Array(junk) }), 'received');
  const shown = texts(await see(/not a readable pass/));
  assert.ok(!shown.includes('Import'), 'no import button');
  await tap(/^Close$/);
  await see(/^Waiting for a pass/);
});

test('removed browser is refused', async () => {
  await tap(new RegExp(`^Remove ${browser}$`));
  await see(/^Pair (another|a) browser$/);
  await assert.rejects(sendFile('generic_github.pkpass'), reason('unrecognized'));
  await tap(/^Close$/);
  await new Promise((r) => setTimeout(r, 1000));
  await assert.rejects(sendFile('generic_github.pkpass'), reason('unreachable'), 'closed sheet does not listen');
});

test('no crash and nothing private in the log', async () => {
  assert.doesNotMatch(await adb('logcat', '-d', '-b', 'crash'), /passcatcher/);
  const log = await adb('logcat', '-d');
  assert.doesNotMatch(log, new RegExp(browser));
  assert.doesNotMatch(log, /StrictMode.*passcatcher|leaked window/i);
});

async function zipEntry(name, entry) {
  const { execFileSync } = await import('node:child_process');
  return execFileSync('unzip', ['-p', new URL(`../resources/fixtures/${name}`, import.meta.url).pathname, entry]).toString();
}
