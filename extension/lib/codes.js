// Draws QR codes and Code 128. A port of QrCodeEncoder.java and Code128Encoder.java, which give exactly the same
// result: src/test/companion/codes.test.mjs compares them. Only Shift_JIS is missing,
// because browsers and Java read a few of its characters differently. Pure functions, no browser APIs.

// ---- QR, byte mode, versions 1 to 20 ----

// For each version: error correction bytes per block, then blocks and data bytes per block, twice.
const BLOCKS = {
  M: [[10, 1, 16, 0, 0], [16, 1, 28, 0, 0], [26, 1, 44, 0, 0], [18, 2, 32, 0, 0], [24, 2, 43, 0, 0], [16, 4, 27, 0, 0],
    [18, 4, 31, 0, 0], [22, 2, 38, 2, 39], [22, 3, 36, 2, 37], [26, 4, 43, 1, 44], [30, 1, 50, 4, 51], [22, 6, 36, 2, 37],
    [22, 8, 37, 1, 38], [24, 4, 40, 5, 41], [24, 5, 41, 5, 42], [28, 7, 45, 3, 46], [28, 10, 46, 1, 47], [26, 9, 43, 4, 44],
    [26, 3, 44, 11, 45], [26, 3, 41, 13, 42]],
  L: [[7, 1, 19, 0, 0], [10, 1, 34, 0, 0], [15, 1, 55, 0, 0], [20, 1, 80, 0, 0], [26, 1, 108, 0, 0], [18, 2, 68, 0, 0],
    [20, 2, 78, 0, 0], [24, 2, 97, 0, 0], [30, 2, 116, 0, 0], [18, 2, 68, 2, 69], [20, 4, 81, 0, 0], [24, 2, 92, 2, 93],
    [26, 4, 107, 0, 0], [30, 3, 115, 1, 116], [22, 5, 87, 1, 88], [24, 5, 98, 1, 99], [28, 1, 107, 5, 108], [30, 5, 120, 1, 121],
    [28, 3, 113, 4, 114], [28, 3, 107, 5, 108]],
};
const FORMAT_BITS = { M: 0, L: 1 };
const ALIGNMENT = [[], [6, 18], [6, 22], [6, 26], [6, 30], [6, 34], [6, 22, 38], [6, 24, 42], [6, 26, 46], [6, 28, 50],
  [6, 30, 54], [6, 32, 58], [6, 34, 62], [6, 26, 46, 66], [6, 26, 48, 70], [6, 26, 50, 74], [6, 30, 54, 78], [6, 30, 56, 82],
  [6, 30, 58, 86], [6, 34, 62, 90]];
const MASKS = [
  (x, y) => (x + y) % 2 === 0, (x, y) => y % 2 === 0, (x) => x % 3 === 0, (x, y) => (x + y) % 3 === 0,
  (x, y) => (Math.floor(x / 3) + Math.floor(y / 2)) % 2 === 0, (x, y) => ((x * y) % 2) + ((x * y) % 3) === 0,
  (x, y) => (((x * y) % 2) + ((x * y) % 3)) % 2 === 0, (x, y) => (((x + y) % 2) + ((x * y) % 3)) % 2 === 0,
];

const EXP = [];
const LOG = [];
for (let i = 0, value = 1; i < 255; i += 1) {
  EXP[i] = value;
  EXP[i + 255] = value;
  LOG[value] = i;
  value <<= 1;
  if (value & 0x100) value ^= 0x11d;
}
const multiply = (a, b) => (a && b ? EXP[LOG[a] + LOG[b]] : 0);

/** The names that a pass may use for a character set, with the number that tells a scanner. */
const CHARSETS = {
  'UTF-8': ['utf-8', 26], UTF8: ['utf-8', 26], 'ISO-8859-1': ['latin1', 3], LATIN1: ['latin1', 3], 'ISO-8859-2': ['iso-8859-2', 4],
  'ISO-8859-15': ['iso-8859-15', 17], 'WINDOWS-1252': ['windows-1252', 23], CP1252: ['windows-1252', 23],
  'US-ASCII': ['ascii', 27], ASCII: ['ascii', 27],
};

/** `{bytes, eci}`. `eci` is null where every scanner understands the bytes anyway. Throws if a character is missing. */
function toBytes(text, encoding) {
  const [charset, eci] = CHARSETS[encoding?.trim().toUpperCase().replaceAll('_', '-') || 'UTF-8'] ?? [];
  if (!charset) throw new Error('unknown character set');
  if (charset === 'utf-8') {
    if (!text.isWellFormed()) throw new Error('broken text');
    const bytes = new TextEncoder().encode(text);
    return { bytes, eci: bytes.some((byte) => byte > 127) ? eci : null };
  }
  let codeOf = (character) => character.codePointAt(0);
  if (charset !== 'latin1' && charset !== 'ascii') { // Browsers only decode these. So look up what each byte means.
    const all = new TextDecoder(charset).decode(Uint8Array.from({ length: 256 }, (_, byte) => byte));
    codeOf = (character) => all.indexOf(character);
  }
  const bytes = Array.from(text, codeOf);
  if (bytes.some((byte) => byte < 0 || byte > (charset === 'ascii' ? 127 : 255))) throw new Error('not in this character set');
  return { bytes, eci: charset === 'ascii' ? null : eci };
}

function dataBytes(bytes, eci, version, capacity) {
  const bits = [];
  const append = (value, count) => {
    for (let i = count - 1; i >= 0; i -= 1) bits.push((value >>> i) & 1);
  };
  if (eci !== null) append((7 << 8) | eci, 12);
  append(4, 4);
  append(bytes.length, version <= 9 ? 8 : 16);
  for (const byte of bytes) append(byte, 8);
  append(0, Math.min(4, capacity * 8 - bits.length));
  while (bits.length % 8) bits.push(0);
  for (let pad = 0xec; bits.length < capacity * 8; pad ^= 0xec ^ 0x11) append(pad, 8);
  return Array.from({ length: capacity }, (_, i) => bits.slice(i * 8, i * 8 + 8).reduce((byte, bit) => byte * 2 + bit, 0));
}

function withCorrection(data, [correction, count1, length1, count2, length2]) {
  const generator = Array(correction).fill(0);
  generator[correction - 1] = 1;
  for (let i = 0, root = 1; i < correction; i += 1, root = multiply(root, 2)) {
    for (let j = 0; j < correction; j += 1) generator[j] = multiply(generator[j], root) ^ (generator[j + 1] ?? 0);
  }
  const blocks = [];
  for (let i = 0, at = 0; i < count1 + count2; i += 1) {
    const length = i < count1 ? length1 : length2;
    const block = data.slice(at, at += length);
    const rest = Array(correction).fill(0);
    for (const byte of block) {
      const factor = byte ^ rest.shift();
      rest.push(0);
      generator.forEach((value, j) => { rest[j] ^= multiply(value, factor); });
    }
    blocks.push({ block, rest });
  }
  const out = [];
  for (let i = 0; i < Math.max(length1, length2); i += 1) for (const { block } of blocks) if (i < block.length) out.push(block[i]);
  for (let i = 0; i < correction; i += 1) for (const { rest } of blocks) out.push(rest[i]);
  return out;
}

/** The fixed parts. `fixed` marks their modules, `dark` colours them. */
function patterns(version, size) {
  const dark = Array.from({ length: size }, () => Array(size).fill(false));
  const fixed = Array.from({ length: size }, () => Array(size).fill(false));
  const set = (x, y, value) => {
    if (x < 0 || y < 0 || x >= size || y >= size) return;
    dark[y][x] = value;
    fixed[y][x] = true;
  };
  const square = (cx, cy, radius, light) => {
    for (let dy = -radius; dy <= radius; dy += 1) {
      for (let dx = -radius; dx <= radius; dx += 1) set(cx + dx, cy + dy, !light.includes(Math.max(Math.abs(dx), Math.abs(dy))));
    }
  };
  for (let i = 0; i < size; i += 1) {
    set(6, i, i % 2 === 0);
    set(i, 6, i % 2 === 0);
  }
  for (const [x, y] of [[3, 3], [size - 4, 3], [3, size - 4]]) square(x, y, 4, [2, 4]);
  const centers = ALIGNMENT[version - 1];
  const last = centers.at(-1);
  for (const y of centers) {
    for (const x of centers) {
      if (!((x === 6 && y === 6) || (x === 6 && y === last) || (x === last && y === 6))) square(x, y, 2, [1]);
    }
  }
  // Room for the format, which depends on the mask.
  for (let i = 0; i <= 8; i += 1) {
    if (i !== 6) {
      set(8, i, false);
      set(i, 8, false);
    }
  }
  for (let i = 0; i < 8; i += 1) {
    set(size - 1 - i, 8, false);
    set(8, size - 1 - i, false);
  }
  set(8, size - 8, true);
  if (version >= 7) {
    let rest = version;
    for (let i = 0; i < 12; i += 1) rest = (rest << 1) ^ ((rest >>> 11) * 0x1f25);
    const bits = (version << 12) | rest;
    for (let i = 0; i < 18; i += 1) {
      const [a, b] = [size - 11 + (i % 3), Math.floor(i / 3)];
      set(a, b, ((bits >>> i) & 1) === 1);
      set(b, a, ((bits >>> i) & 1) === 1);
    }
  }
  return { dark, fixed };
}

function fill(dark, fixed, data, size) {
  let at = 0;
  for (let right = size - 1; right >= 1; right -= 2) {
    if (right === 6) right = 5;
    for (let step = 0; step < size; step += 1) {
      const y = (right + 1) & 2 ? step : size - 1 - step;
      for (const x of [right, right - 1]) {
        if (!fixed[y][x] && at < data.length * 8) {
          dark[y][x] = ((data[at >>> 3] >>> (7 - (at & 7))) & 1) === 1;
          at += 1;
        }
      }
    }
  }
}

function drawFormat(dark, level, mask, size) {
  const data = (FORMAT_BITS[level] << 3) | mask;
  let rest = data;
  for (let i = 0; i < 10; i += 1) rest = (rest << 1) ^ ((rest >>> 9) * 0x537);
  const bits = ((data << 10) | rest) ^ 0x5412;
  const bit = (i) => ((bits >>> i) & 1) === 1;
  for (let i = 0; i <= 5; i += 1) dark[i][8] = bit(i);
  dark[7][8] = bit(6);
  dark[8][8] = bit(7);
  dark[8][7] = bit(8);
  for (let i = 9; i < 15; i += 1) dark[8][14 - i] = bit(i);
  for (let i = 0; i < 8; i += 1) dark[8][size - 1 - i] = bit(i);
  for (let i = 8; i < 15; i += 1) dark[size - 15 + i][8] = bit(i);
  dark[size - 8][8] = true;
}

/** How hard a code is to read. The mask with the lowest value is used. */
function penalty(dark, size) {
  let total = 0;
  const columns = dark.map((_, x) => dark.map((row) => row[x]));
  for (const line of [...dark, ...columns]) {
    const text = line.map((value) => (value ? '1' : '0')).join('');
    for (const [run] of text.matchAll(/0{5,}|1{5,}/g)) total += run.length - 2;
    for (let i = 0; i + 11 <= size; i += 1) {
      if (text.startsWith('10111010000', i) || text.startsWith('00001011101', i)) total += 40;
    }
  }
  for (let y = 0; y + 1 < size; y += 1) {
    for (let x = 0; x + 1 < size; x += 1) {
      const value = dark[y][x];
      if (value === dark[y][x + 1] && value === dark[y + 1][x] && value === dark[y + 1][x + 1]) total += 3;
    }
  }
  const count = dark.flat().filter(Boolean).length;
  return total + Math.floor(Math.abs(count * 20 - size * size * 10) / (size * size)) * 10;
}

/** The rows of a QR code, true is dark. Throws if the text is too long or not in its character set. */
export function encodeQr(text, encoding) {
  if (!text) throw new Error('empty');
  const { bytes, eci } = toBytes(text, encoding);
  for (const level of ['M', 'L']) {
    for (let version = 1; version <= 20; version += 1) {
      const blocks = BLOCKS[level][version - 1];
      const capacity = blocks[1] * blocks[2] + blocks[3] * blocks[4];
      if ((eci === null ? 0 : 12) + 4 + (version <= 9 ? 8 : 16) + bytes.length * 8 > capacity * 8) continue;
      const size = 17 + 4 * version;
      const { dark, fixed } = patterns(version, size);
      fill(dark, fixed, withCorrection(dataBytes(bytes, eci, version, capacity), blocks), size);
      let best = null;
      MASKS.forEach((inverts, mask) => {
        const masked = dark.map((row, y) => row.map((value, x) => (fixed[y][x] ? value : value !== inverts(x, y))));
        drawFormat(masked, level, mask, size);
        const cost = penalty(masked, size);
        if (!best || cost < best.cost) best = { cost, masked };
      });
      return best.masked;
    }
  }
  throw new Error('too long');
}

// ---- Code 128, sets B and C ----

// The widths of bars and spaces of each symbol.
const SYMBOLS = ('212222 222122 222221 121223 121322 131222 122213 122312 132212 221213 221312 231212 112232 122132 122231 113222 '
  + '123122 123221 223211 221132 221231 213212 223112 312131 311222 321122 321221 312212 322112 322211 212123 212321 232121 111323 '
  + '131123 131321 112313 132113 132311 211313 231113 231311 112133 112331 132131 113123 113321 133121 313121 211331 231131 213113 '
  + '213311 213131 311123 311321 331121 312113 312311 332111 314111 221411 431111 111224 111422 121124 121421 141122 141221 112214 '
  + '112412 122114 122411 142112 142211 241211 221114 413111 241112 134111 111242 121142 121241 114212 124112 124211 411212 421112 '
  + '421211 212141 214121 412121 111143 111341 131141 114113 114311 411113 411311 113141 114131 311141 411131 211412 211214 211232 '
  + '2331112').split(' ');
const MAX_SYMBOLS = 80;

/** The modules of a Code 128 from left to right, true is dark. Throws if the text is too long or not plain ASCII. */
export function encodeCode128(text) {
  if (!/^[\x20-\x7e]+$/.test(text) || text.length > 2 * MAX_SYMBOLS) throw new Error('not possible');
  const symbols = [];
  let numeric = false;
  for (let i = 0; i < text.length;) {
    const pairs = Math.floor(/^\d*/.exec(text.slice(i))[0].length / 2);
    if (pairs >= 2 || (i === 0 && text.length === 2 && pairs === 1)) {
      symbols.push(i === 0 ? 105 : 99);
      numeric = true;
      for (const end = i + pairs * 2; i < end; i += 2) symbols.push(Number(text.slice(i, i + 2)));
      if (i === text.length) break;
    }
    if (i === 0) symbols.push(104);
    if (numeric) symbols.push(100);
    numeric = false;
    symbols.push(text.charCodeAt(i) - 32);
    i += 1;
  }
  if (symbols.length > MAX_SYMBOLS + 1) throw new Error('too long');
  symbols.push(symbols.reduce((sum, symbol, i) => sum + symbol * Math.max(i, 1), 0) % 103, 106);
  return symbols.flatMap((symbol) => [...SYMBOLS[symbol]].flatMap((width, i) => Array(Number(width)).fill(i % 2 === 0)));
}

// ---- What a pass says ----

const NAMES = { AZTEC: 'Aztec', PDF417: 'PDF417', DATAMATRIX: 'Data Matrix', EAN13: 'EAN-13', EAN8: 'EAN-8', UPCA: 'UPC-A', QR: 'QR', QRCODE: 'QR', CODE128: 'Code 128' };
/** Wider ones would not fit the card with whole pixels, and a scanner would fail. */
const MAX_BARS = 400;

/**
 * Takes the first code that can be drawn, like the app. `codes` are `{format, message, encoding, caption}`.
 * Returns null without a code, `{rows, linear, caption}` or, if it cannot be drawn, `{name}`, null for an unknown kind.
 */
export function pickCode(codes) {
  let name;
  for (const { format, message, encoding, caption } of codes) {
    if (typeof message !== 'string' || !message) continue;
    const kind = String(format ?? '').toUpperCase().replace(/^PKBARCODEFORMAT|[-_ ]/g, '');
    name ??= NAMES[kind] ?? '';
    try {
      if (kind === 'QR' || kind === 'QRCODE') {
        return { rows: encodeQr(message, typeof encoding === 'string' ? encoding : ''), linear: false, caption, message };
      }
      if (kind === 'CODE128') {
        const bars = encodeCode128(message);
        if (bars.length <= MAX_BARS) return { rows: [bars], linear: true, caption, message };
      }
    } catch {
      // The next one may work.
    }
  }
  return name === undefined ? null : { name: name || null };
}
