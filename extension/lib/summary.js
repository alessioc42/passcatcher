// Reads what the viewer shows of a pass file. The file comes from anywhere, so sizes are limited, and what is not
// understood is left out: the phone decides what is a pass.

import { pickCode } from './codes.js';
import { looksLikeZip } from './detect.js';

const MAX_ENTRIES = 1000;
const MAX_JSON = 1024 * 1024;
const MAX_IMAGE = 4 * 1024 * 1024;
const MAX_PIXELS = 4096;
const MAX_TEXT = 120;
const MAX_LONG_TEXT = 4000;
const MAX_FIELDS = 60;
/** On the card there is room for a few short ones. */
const CARD_FIELDS = 4;
const CARD_LENGTH = 24;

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

/** A text without control or direction characters, or null. A long one keeps its lines. */
function text(value, limit = MAX_TEXT) {
  if (typeof value !== 'string' && typeof value !== 'number') return null;
  const clean = (line) => line.replace(/[\p{Cc}\p{Cf}]+/gu, ' ').trim();
  const whole = String(value).slice(0, 4 * MAX_LONG_TEXT);
  const result = limit === MAX_TEXT ? clean(whole) : whole.split(/\r\n?|\n/).map(clean).join('\n').replace(/\n{3,}/g, '\n\n').trim();
  return result ? [...result].slice(0, limit).join('') : null;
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

/** The texts that a pass has for the first of `languages`, otherwise for English. */
async function translations(bytes, files, languages) {
  const wanted = [...languages.flatMap((language) => [language, language.split('-')[0]]), 'base', 'en']
    .map((language) => `${language}.lproj/pass.strings`.toLowerCase());
  const names = new Map([...files.keys()].map((name) => [name.toLowerCase(), name]));
  const name = names.get(wanted.find((path) => names.has(path)));
  const found = new Map();
  if (!name) return found;
  const data = await read(bytes, files.get(name), MAX_JSON).catch(() => new Uint8Array());
  const charset = data[0] === 0xfe && data[1] === 0xff ? 'utf-16be' : data[0] === 0xff && data[1] === 0xfe ? 'utf-16le' : 'utf-8';
  const quoted = '"((?:[^"\\\\]|\\\\[^])*)"';
  const plain = (raw) => raw.replace(/\\(?:[uU]([\da-fA-F]{4})|([^]))/g, (_, hex, character) => (
    hex ? String.fromCharCode(parseInt(hex, 16)) : { n: '\n', r: '\n', t: ' ' }[character] ?? character));
  for (const [, key, value] of new TextDecoder(charset).decode(data).matchAll(new RegExp(`^[ \\t]*${quoted}\\s*=\\s*${quoted}\\s*;`, 'gm'))) {
    found.set(plain(key), plain(value));
  }
  return found;
}

/** A value as people write it: dates, amounts and percentages in their language. */
function valueOf(field, translate, language) {
  const { value, attributedValue, dateStyle, timeStyle, currencyCode, numberStyle } = field;
  const style = (name) => ({ PKDateStyleShort: 'short', PKDateStyleMedium: 'medium', PKDateStyleLong: 'long', PKDateStyleFull: 'full' })[name];
  try {
    if (typeof value === 'number' && typeof currencyCode === 'string') return value.toLocaleString(language, { style: 'currency', currency: currencyCode });
    if (typeof value === 'number' && numberStyle === 'PKNumberStylePercent') return value.toLocaleString(language, { style: 'percent' });
    if (typeof value === 'number') return value.toLocaleString(language, { useGrouping: false, maximumFractionDigits: 10 });
    if (typeof value === 'string' && (style(dateStyle) || style(timeStyle))) {
      const [, day, time] = /^(\d{4}-\d\d-\d\d)(?:T(\d\d:\d\d)(?::\d\d(?:\.\d+)?)?(?:Z|[+-]\d\d:?\d\d)?)?$/.exec(value.trim()) ?? [];
      // A day is the same everywhere, and some times are meant as they are written.
      const written = !time || field.ignoresTimeZone === true || !style(timeStyle);
      const date = new Date(written ? `${day}T${time ?? '00:00'}Z` : value.trim());
      if (day && !Number.isNaN(date.getTime())) {
        return date.toLocaleString(language, {
          dateStyle: style(dateStyle) ?? (time ? undefined : 'medium'), timeStyle: time ? style(timeStyle) : undefined, timeZone: written ? 'UTC' : undefined,
        });
      }
    }
  } catch {
    // An unknown currency, for example. Shown as it is.
  }
  const shown = text(value, MAX_LONG_TEXT) === null ? attributedValue : value;
  const translated = translate(shown);
  // Some issuers put links here. Only their text is shown.
  return shown === value || typeof translated !== 'string' ? translated : translated.replace(/<br\s*\/?>/gi, '\n').replace(/<[^<>]*>/g, '')
    .replace(/&(amp|lt|gt|quot|#39|nbsp);/g, (_, name) => ({ amp: '&', lt: '<', gt: '>', quot: '"', '#39': "'", nbsp: ' ' })[name]);
}

const list = (value) => (Array.isArray(value) ? value.filter((entry) => entry && typeof entry === 'object').slice(0, MAX_FIELDS) : []);

/**
 * Sorts fields into those for the card and the rest. A field with the content of the code stays off the card:
 * the code is hidden there until the user clicks it.
 */
function split(front, back, code) {
  const fields = [];
  const details = [];
  for (const field of front) {
    const secret = code?.message?.length > 3 && field.value.includes(code.message);
    const fits = field.label && field.label.length <= CARD_LENGTH && field.value.length <= CARD_LENGTH && !field.value.includes('\n');
    (fits && !secret && fields.length < CARD_FIELDS ? fields : details).push(field);
  }
  return { fields, details: [...details, ...back].slice(0, MAX_FIELDS) };
}

/** `{rows, linear, caption}`, `{name}` or null, see codes.js. The caption is what people can type in. */
function codeOf(codes) {
  const code = pickCode(codes);
  if (!code?.rows) return code;
  const caption = text(code.caption) ?? text(code.message);
  return { ...code, caption: caption?.length <= 48 ? caption : null };
}

const validDate = (value) => {
  const date = new Date(typeof value === 'string' ? value : NaN);
  return Number.isNaN(date.getTime()) ? null : date;
};

/** What the pass calls itself: the main field if it is text for people, otherwise its description. */
function titleOf(pass, style, translate) {
  const values = list(pass[style]?.primaryFields).map((field) => text(translate(field.value)));
  // A name such as "event_title" stands for a text in another file.
  if (values.length && values.every((value) => value && !/^\w*_\w*$/.test(value))) {
    if (style === 'boardingPass' && values.length === 2) return { title: values.join(' → '), used: 2 };
    if (style === 'eventTicket') return { title: values[0], used: 1 };
  }
  return { title: text(translate(pass.description)), used: 0 };
}

function readPass(pass, strings, language) {
  const translate = (value) => strings.get(value) ?? value;
  const style = ['boardingPass', 'eventTicket', 'coupon', 'storeCard', 'generic'].find((name) => pass[name]);
  const { title, used } = titleOf(pass, style, translate);
  const fields = (entries) => entries.map((field) => ({
    label: text(translate(field.label)) ?? '', value: text(valueOf(field, translate, language), MAX_LONG_TEXT),
  })).filter(({ value }) => value !== null);
  const code = codeOf(list([...list(pass.barcodes), pass.barcode]).map((entry) => (
    { format: entry.format, message: entry.message, encoding: entry.messageEncoding, caption: entry.altText })));
  const { primaryFields, headerFields, secondaryFields, auxiliaryFields, backFields } = pass[style] ?? {};
  return {
    title,
    issuer: text(translate(pass.organizationName)),
    date: validDate(pass.relevantDate),
    expires: validDate(pass.expirationDate),
    colour: colour(pass.backgroundColor),
    code,
    ...split(fields([...list(primaryFields).slice(used), ...list(headerFields), ...list(secondaryFields), ...list(auxiliaryFields)]),
      fields(list(backFields)), code),
  };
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

/**
 * `{title, issuer, date, expires, colour, logo, code, fields, details, count}`, null or empty if unknown. `logo` is a
 * PNG file, `code` see codeOf(), and fields are `{label, value}`. A file with several passes has only the basics.
 */
export async function summarize(bytes, languages = ['en'], inBundle = false) {
  const summary = { title: null, issuer: null, date: null, expires: null, colour: null, logo: null, code: null, fields: [], details: [], count: 1 };
  try {
    const files = entries(bytes);
    const passes = [...files.keys()].filter((name) => /\.pkpass$/i.test(name));
    if (files.has('pass.json')) {
      const pass = await parse(bytes, files.get('pass.json'));
      Object.assign(summary, readPass(pass, await translations(bytes, files, languages), languages[0]), { logo: await logoOf(bytes, files) });
    } else if (passes.length && !inBundle) { // Bundles in bundles could go on for ever.
      const first = await read(bytes, files.get(passes[0]), 16 * MAX_JSON);
      if (looksLikeZip(first)) Object.assign(summary, await summarize(first, languages, true));
      if (passes.length > 1) Object.assign(summary, { expires: null, code: null, fields: [], details: [] });
      summary.count = passes.length;
    } else if (files.has('order.json')) {
      const order = await parse(bytes, files.get('order.json'));
      summary.title = text(order.merchant?.displayName);
    } else if (files.has('main.json')) {
      const pass = await parse(bytes, files.get('main.json'));
      summary.title = text(pass.description);
      summary.colour = colour(pass.accentColor);
      const { format, message, alternativeText: caption } = pass.barCode ?? {};
      summary.code = codeOf([{ format, message, caption }]);
      const fields = list(pass.fields).map((field) => ({ label: text(field.label) ?? '', value: text(field.value, MAX_LONG_TEXT), hide: field.hide }))
        .filter(({ value }) => value !== null);
      const plain = (entries) => entries.map(({ label, value }) => ({ label, value }));
      Object.assign(summary, split(plain(fields.filter(({ hide }) => !hide)), plain(fields.filter(({ hide }) => hide)), summary.code));
    }
  } catch {
    // Shown with its filename.
  }
  return summary;
}
