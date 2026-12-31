// Reads what the viewer shows of a pass file. The file comes from anywhere, so sizes are limited, and what is not
// understood is left out: the phone decides what is a pass.

import { looksLikeZip } from './detect.js';

const MAX_ENTRIES = 1000;
const MAX_JSON = 1024 * 1024;
const MAX_IMAGE = 4 * 1024 * 1024;
const MAX_PIXELS = 4096;
const MAX_TEXT = 120;

/** The files of a ZIP archive as a map from name to `{method, start, size}`, from its directory at the end. */
function entries(bytes) {
  const view = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
  const found = new Map();
  let end = bytes.length - 22;
  while (end >= 0 && end > bytes.length - 22 - 65_536 && view.getUint32(end, true) !== 0x06054b50) end -= 1;
  if (end < 0 || view.getUint32(end, true) !== 0x06054b50) throw new Error('no directory');
  const count = Math.min(view.getUint16(end + 10, true), MAX_ENTRIES);
  let at = view.getUint32(end + 16, true);
  for (let i = 0; i < count; i += 1) {
    if (view.getUint32(at, true) !== 0x02014b50) throw new Error('broken directory');
    const [name, extra, comment] = [28, 30, 32].map((offset) => view.getUint16(at + offset, true));
    found.set(new TextDecoder().decode(bytes.subarray(at + 46, at + 46 + name)), {
      method: view.getUint16(at + 10, true), size: view.getUint32(at + 20, true), header: view.getUint32(at + 42, true),
    });
    at += 46 + name + extra + comment;
  }
  return found;
}

async function read(bytes, entry, limit) {
  const view = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
  const start = entry.header + 30 + view.getUint16(entry.header + 26, true) + view.getUint16(entry.header + 28, true);
  const data = bytes.subarray(start, start + entry.size);
  if (entry.method === 0) {
    if (data.length > limit) throw new Error('too large');
    return data;
  }
  if (entry.method !== 8) throw new Error('unknown compression');
  const reader = new Blob([data]).stream().pipeThrough(new DecompressionStream('deflate-raw')).getReader();
  const chunks = [];
  let size = 0;
  for (;;) {
    const { done, value } = await reader.read();
    if (done) break;
    size += value.length;
    if (size > limit) {
      await reader.cancel();
      throw new Error('too large');
    }
    chunks.push(value);
  }
  return new Uint8Array(await new Blob(chunks).arrayBuffer());
}

const parse = async (bytes, entry) => JSON.parse(new TextDecoder().decode(await read(bytes, entry, MAX_JSON)));

/** A short text without control or direction characters, or null. */
function text(value) {
  if (typeof value !== 'string' && typeof value !== 'number') return null;
  const clean = String(value).replace(/[\p{Cc}\p{Cf}]+/gu, ' ').trim();
  return clean ? [...clean].slice(0, MAX_TEXT).join('') : null;
}

/** `#rrggbb` for the ways a pass may write a colour, or null. */
export function colour(value) {
  const parts = /^\s*rgb\(\s*(\d{1,3})\s*,\s*(\d{1,3})\s*,\s*(\d{1,3})\s*\)\s*$/i.exec(value)?.slice(1).map(Number)
    ?? /^\s*#([\da-f]{2})([\da-f]{2})([\da-f]{2})\s*$/i.exec(value)?.slice(1).map((part) => parseInt(part, 16));
  return parts?.every((part) => part <= 255) ? `#${parts.map((part) => part.toString(16).padStart(2, '0')).join('')}` : null;
}

/** Whether white text is easier to read on this colour than black. */
export function isDark(hex) {
  const [red, green, blue] = [1, 3, 5].map((at) => parseInt(hex.slice(at, at + 2), 16) / 255)
    .map((part) => (part <= 0.04045 ? part / 12.92 : ((part + 0.055) / 1.055) ** 2.4));
  return 0.2126 * red + 0.7152 * green + 0.0722 * blue < 0.179;
}

/** What the pass calls itself: the main field if it is text for people, otherwise its description. */
function titleOf(pass) {
  const style = ['boardingPass', 'eventTicket', 'coupon', 'storeCard', 'generic'].find((name) => pass[name]);
  const fields = pass[style]?.primaryFields;
  const values = Array.isArray(fields) ? fields.map((field) => text(field?.value)) : [];
  // A name such as "event_title" stands for a text in another file.
  if (values.length && values.every((value) => value && !/^\w*_\w*$/.test(value))) {
    if (style === 'boardingPass' && values.length === 2) return values.join(' → ');
    if (style === 'eventTicket') return values[0];
  }
  return text(pass.description);
}

async function logoOf(bytes, files) {
  for (const name of ['logo@2x.png', 'logo.png', 'icon@2x.png', 'icon.png']) {
    if (!files.has(name)) continue;
    const image = await read(bytes, files.get(name), MAX_IMAGE).catch(() => null);
    if (image?.length < 24 || image?.[0] !== 0x89 || image[1] !== 0x50) continue;
    const view = new DataView(image.buffer, image.byteOffset);
    if (view.getUint32(16) <= MAX_PIXELS && view.getUint32(20) <= MAX_PIXELS) return image;
  }
  return null;
}

/** `{title, issuer, date, colour, logo, count}`, each of them null if unknown. `logo` is a PNG file. */
export async function summarize(bytes) {
  const summary = { title: null, issuer: null, date: null, colour: null, logo: null, count: 1 };
  try {
    const files = entries(bytes);
    const passes = [...files.keys()].filter((name) => /\.pkpass$/i.test(name));
    if (files.has('pass.json')) {
      const pass = await parse(bytes, files.get('pass.json'));
      const date = new Date(typeof pass.relevantDate === 'string' ? pass.relevantDate : NaN);
      Object.assign(summary, {
        title: titleOf(pass),
        issuer: text(pass.organizationName),
        date: Number.isNaN(date.getTime()) ? null : date,
        colour: colour(pass.backgroundColor),
        logo: await logoOf(bytes, files),
      });
    } else if (passes.length) {
      const first = await read(bytes, files.get(passes[0]), 16 * MAX_JSON);
      if (looksLikeZip(first)) Object.assign(summary, await summarize(first));
      summary.count = passes.length;
    } else if (files.has('order.json')) {
      const order = await parse(bytes, files.get('order.json'));
      summary.title = text(order.merchant?.displayName);
    } else if (files.has('main.json')) {
      const pass = await parse(bytes, files.get('main.json'));
      summary.title = text(pass.description);
      summary.colour = colour(pass.accentColor);
    }
  } catch {
    // Shown with its filename.
  }
  return summary;
}
