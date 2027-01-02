// Drives the development app on an emulator through adb and uiautomator.
import assert from 'node:assert/strict';
import { execFile } from 'node:child_process';
import { promisify } from 'node:util';

const run = promisify(execFile);
const ADB = process.env.ADB || 'adb';
export const PACKAGE = 'dev.alessioc42.passcatcher.dev';
const ACTIVITY = `${PACKAGE}/dev.alessioc42.passcatcher.MainActivity`;
export const PHONE = '127.0.0.1:47837';
const GUEST = '10.0.2.15'; // Where "adb emu redir" delivers.

export const adb = async (...args) => (await run(ADB, args, { maxBuffer: 1 << 26 })).stdout;
export const shell = (command) => adb('shell', command);
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const unescape = (s) => s.replace(/&#(\d+);/g, (_, n) => String.fromCodePoint(+n))
  .replaceAll('&quot;', '"').replaceAll('&apos;', "'").replaceAll('&lt;', '<').replaceAll('&gt;', '>').replaceAll('&amp;', '&');

export async function prepare() {
  const props = await shell('getprop ro.kernel.qemu; getprop sys.boot_completed');
  assert.match(props, /^1\s+1/, 'This test only runs on a booted emulator');
  await adb('emu', 'redir', 'add', 'tcp:47837:47837').catch(() => {}); // Fails if it already exists.
  await shell(`am force-stop ${PACKAGE}; input keyevent KEYCODE_WAKEUP; wm dismiss-keyguard; logcat -c; `
    + 'for s in window_animation_scale transition_animation_scale animator_duration_scale; do settings put global $s 0; done');
}

export const screen = async () => nodes(await adb('exec-out', 'uiautomator dump /dev/tty 2>/dev/null'));

/** The nodes of every app window from top to bottom, for split screen. Needs Android 14. */
export async function appWindows() {
  const file = '/sdcard/passcatcher-e2e.xml';
  const xml = await adb('exec-out', `uiautomator dump --windows ${file} >/dev/null; cat ${file}; rm ${file}`);
  return xml.split('<window ').filter((part) => part.includes('type="TYPE_APPLICATION"'))
    .map((part) => ({ top: +/bounds="\[\d+,(\d+)\]/.exec(part)[1], nodes: nodes(part) }))
    .sort((a, b) => a.top - b.top).map((window) => window.nodes);
}

function nodes(xml) {
  return [...xml.matchAll(/<node [^>]*?text="([^"]*)"[^>]*?class="([^"]*)"[^>]*?content-desc="([^"]*)"[^>]*?bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"/g)]
    .map(([, text, type, label, x1, y1, x2, y2]) => ({
      text: unescape(text), type, label: unescape(label), x: (+x1 + +x2) >> 1, y: (+y1 + +y2) >> 1 }));
}

/** Waits until a text or label matches and returns that node. */
export async function see(pattern, timeout = 15000) {
  const end = Date.now() + timeout;
  let nodes = [];
  do {
    nodes = await screen();
    const hit = nodes.find((n) => pattern.test(n.text) || pattern.test(n.label));
    if (hit) return Object.assign(hit, { all: nodes });
  } while (Date.now() < end);
  throw new Error(`${pattern} did not appear. On screen: ${JSON.stringify(nodes.map((n) => n.text || n.label).filter(Boolean))}`);
}

export async function tap(pattern) {
  const node = await see(pattern);
  await sleep(400); // Together with the dump this outlasts the guard against accidental taps.
  await shell(`input tap ${node.x} ${node.y}`);
}

/** From a pass back to the start page. Until it has closed, "am start" would only bring the task to the front. */
export async function leavePass() {
  await shell('input keyevent KEYCODE_BACK');
  await see(/^Saved passes$/);
}

/** Opens the receive sheet the way the launcher shortcut does. */
export const startReceiver = () => shell(`am start -W -n ${ACTIVITY} -a dev.alessioc42.passcatcher.action.RECEIVE`);

/** Opens it and makes it listen where the emulator forwards to. */
export async function openReceiver() {
  await startReceiver();
  const { all } = await see(/^10\.0\.2\.\d+(:\d+)?$/);
  const other = new RegExp(`^Use ${GUEST.replaceAll('.', '\\.')},`);
  if (all.some((n) => other.test(n.label))) {
    await tap(other);
    await see(new RegExp(`^${GUEST.replaceAll('.', '\\.')}.*, in use$`));
  }
  assert.equal((await see(new RegExp(`^${GUEST.replaceAll('.', '\\.')}(:\\d+)?$`))).text, GUEST, 'preferred port');
}

export async function newCode() {
  const code = /^[0-9A-Z]{4}(-[0-9A-Z]{4}){3}$/;
  if (!(await screen()).some((n) => code.test(n.text))) await tap(/^Pair (another|a) browser$/);
  return (await see(code)).text;
}
