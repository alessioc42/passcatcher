// The shipped protocol.js against the installed development app on an emulator, including its UI.
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { readFileSync } from 'node:fs';
import { after, before, test } from 'node:test';
import { PACKAGE, PHONE, adb, appWindows, leavePass, newCode, openReceiver, prepare, see, shell, tap } from './adb.mjs';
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
  await tap(/^Open pass$/);
  await see(/^Pass fields$/);
  await see(new RegExp(json.description));
  assert.match(await shell('dumpsys activity activities | grep -m1 topResumedActivity'), /PassDetailActivity/, 'details opened');
});

test('declined link is not imported and the phone keeps listening', async () => {
  await leavePass();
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

test('a link from another app goes first and the waiting pass comes back', async () => {
  const big = execFileSync('python3', ['-c', `import io,os,sys,zipfile
out=io.BytesIO()
with zipfile.ZipFile(out,"w") as z:
  z.writestr("pass.json",'{"description":"Large Ticket","organizationName":"Big Hall","generic":{}}')
  for i in range(3): z.writestr(f"extra{i}.bin",os.urandom(5<<20))
  z.writestr("extra.bin",os.urandom(16*1024*1024-out.tell()-700))
sys.stdout.buffer.write(out.getvalue())`], { maxBuffer: 1 << 25 });
  assert.ok(big.length > 16_700_000 && big.length <= pcc.MAX_ARCHIVE_BYTES, `${big.length}`);
  assert.equal(await pcc.send({ address: PHONE, key, transferId: pcc.newTransferId(), bytes: new Uint8Array(big), filename: 'big.pkpass' }), 'received');
  await see(/^Large Ticket$/);
  const url = fixture('google_wallet_event.url').toString().trim();
  await shell(`am start -W -a android.intent.action.VIEW -n ${PACKAGE}/dev.alessioc42.passcatcher.MainActivity -d '${url}'`);
  assert.ok(!texts(await see(/^Saved in PassCatcher$/)).includes('Large Ticket'), 'the link goes first');
  await see(/^Large Ticket$/); // The message closes by itself.

  // Now one that asks first. The pass must stay away until that question is settled, also after a rotation.
  await shell(`am start -W -a android.intent.action.VIEW -n ${PACKAGE}/dev.alessioc42.passcatcher.MainActivity -d 'https://unknown-host.example/pass'`);
  await see(/unknown-host\.example/);
  await shell('settings put system accelerometer_rotation 0; settings put system user_rotation 1');
  await new Promise((r) => setTimeout(r, 1500));
  assert.ok(!texts(await see(/unknown-host\.example/)).includes('Large Ticket'));
  await shell('settings put system user_rotation 0');
  await tap(/^Cancel$/i);
  await see(/^Large Ticket$/);
  await tap(/^Decline$/);
  await see(/^Waiting for a pass/);
});

test('two windows of the app: the visible one is in charge', async () => {
  const task = async () => (await shell('dumpsys activity activities | grep -m1 topResumedActivity')).match(/ t(\d+)/)[1];
  const first = await task();
  assert.equal(await sendFile('sample_event_ticket.pkpass'), 'received');
  await see(/^Import this pass\?$/);
  const url = fixture('google_wallet_event.url').toString().trim();
  // NEW_TASK and MULTIPLE_TASK, as when a mail app keeps the link in its own window.
  await shell('input keyevent KEYCODE_HOME; sleep 1');
  await shell(`am start -W -f 0x18000000 -a android.intent.action.VIEW -n ${PACKAGE}/dev.alessioc42.passcatcher.MainActivity -d '${url}'`);
  await see(/^Saved in PassCatcher$/);
  const second = await task();
  assert.notEqual(second, first);
  await tap(/^Decline$/);
  await see(/^Waiting for a pass/);

  await shell('input keyevent KEYCODE_APP_SWITCH; sleep 1; input keyevent KEYCODE_APP_SWITCH; sleep 2');
  assert.equal(await task(), first, 'back in the first window');
  await see(/^Waiting for a pass/);
  assert.equal(await sendFile('generic_github.pkpass'), 'received', 'the second window did not stop it');
  await see(/^Import this pass\?$/);
  await tap(/^Decline$/);
  await see(/^Waiting for a pass/);
});

test('a second window that fails and closes leaves the waiting pass alone', async () => {
  assert.equal(await sendFile('sample_event_ticket.pkpass'), 'received');
  await see(/^Import this pass\?$/);
  await shell('input keyevent KEYCODE_HOME; sleep 1');
  await shell(`am start -W -f 0x18000000 -a android.intent.action.VIEW -n ${PACKAGE}/dev.alessioc42.passcatcher.MainActivity -d 'https://unknown-host.example/pass'`);
  await tap(/^Fetch$/i);
  await see(/^Dismiss$/i);
  await shell('input keyevent KEYCODE_BACK; sleep 2');
  assert.doesNotMatch(await shell('dumpsys activity activities | grep -m1 topResumedActivity'), /passcatcher/, 'second window closed');
  await shell(`am start -W -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n ${PACKAGE}/dev.alessioc42.passcatcher.MainActivity`);
  await tap(/^Dismiss$/i);
  await see(/^Import this pass\?$/);
  await tap(/^Decline$/);
  await see(/^Waiting for a pass/);
});

test('split screen: the sheet in one window and an import in the other', { timeout: 100_000 }, async () => {
  const main = `${PACKAGE}/dev.alessioc42.passcatcher.MainActivity`;
  /** Waits for `pattern` in the top (0), bottom (1) or any (null) window. Each has only its dialog, if one is open. */
  const seeIn = async (half, pattern, absent) => {
    let windows;
    for (const end = Date.now() + 15000; Date.now() < end;) {
      windows = await appWindows();
      const found = windows.findIndex((w, i) => (half ?? i) === i && w.some((n) => pattern.test(n.text) || pattern.test(n.label)));
      const node = windows[found]?.find((n) => pattern.test(n.text) || pattern.test(n.label));
      if (node && !(absent && windows.flat().some((n) => absent.test(n.text)))) return { ...node, half: found };
    }
    throw new Error(`${pattern} did not appear in window ${half}. On screen: ${
      JSON.stringify(windows.map((w) => w.map((n) => n.text || n.label).filter(Boolean)))}`);
  };
  const tapIn = async (half, pattern) => {
    const node = await seeIn(half, pattern);
    await new Promise((r) => setTimeout(r, 500));
    await shell(`input tap ${node.x} ${node.y}`);
  };
  const question = /^Import this pass\?$/;

  await shell(`am force-stop ${PACKAGE}; am start -W -n ${main}; input keyevent KEYCODE_HOME; sleep 1; am start -W -f 0x18000000 -a android.intent.action.MAIN -n ${main}`);
  const task = (await shell('dumpsys activity activities | grep "Hist .*MainActivity"')).match(/ t(\d+)}\s*$/)[1];
  await shell(`wm shell splitscreen moveToSideStage ${task} 1; sleep 2`);
  try {
    await tapIn(1, /^More options$/);
    await tapIn(1, /^Receive from browser$/);
    await seeIn(1, /^10\.0\.2\.\d+/); // Not in the other window.
    if ((await appWindows())[1].some((n) => n.label.startsWith('Use 10.0.2.15,'))) {
      await tapIn(1, /^Use 10\.0\.2\.15,/);
      await seeIn(1, /^10\.0\.2\.15, .*, in use$/);
    }
    await seeIn(1, /^10\.0\.2\.15$/);

    // An import in the other window does not stop the receiver under the visible sheet.
    await tapIn(0, /^Paste a wallet link$/);
    await shell("input text 'https://unknown-host.example/pass'; sleep 1; input keyevent KEYCODE_BACK; sleep 1");
    await tapIn(0, /^Import$/);
    await seeIn(0, /unknown-host\.example/);
    await seeIn(1, /^Waiting for a pass/);
    assert.equal(await sendFile('sample_event_ticket.pkpass'), 'received');
    await seeIn(1, question);
    await tapIn(0, /^Cancel$/i);
    await seeIn(0, /^Saved passes$/);
    await seeIn(1, question);

    // A link from another app hides the waiting pass, in whichever window it is, until its question is settled.
    await shell(`am start -W -f 0x10000000 -a android.intent.action.VIEW -n ${main} -d 'https://other-host.example/pass'`);
    const { half } = await seeIn(null, /other-host\.example/, question);
    await tapIn(half, /^Cancel$/i);
    await tapIn(half, /^Decline$/);
    await seeIn(half, /^Waiting for a pass/);
    assert.equal(await sendFile('generic_github.pkpass'), 'received');
    await seeIn(half, question);
  } finally {
    await shell(`wm shell splitscreen exitSplitScreen ${task}; am force-stop ${PACKAGE}`);
  }
  await openReceiver();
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
  return execFileSync('unzip', ['-p', new URL(`../resources/fixtures/${name}`, import.meta.url).pathname, entry]).toString();
}
