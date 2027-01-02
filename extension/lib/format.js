// Small input helpers for the pairing page. Pure functions.

/** Upper case, in groups of four. `caret` is moved so that it stays behind the same character. */
export function formatCode(raw, caret = raw.length) {
  const clean = (text) => text.toUpperCase().replace(/[^0-9A-Z]/g, '');
  const group = (text) => text.match(/.{1,4}/g)?.join('-') ?? '';
  const characters = clean(raw).slice(0, 16);
  const before = Math.min(clean(raw.slice(0, caret)).length, characters.length);
  return { value: group(characters), caret: group(characters.slice(0, before)).length };
}

/** What names of phones and browsers may take. */
export const NAME_BYTES = 64;

/** Cuts to at most `maxBytes` of UTF-8 without splitting a character. */
export function truncateUtf8(text, maxBytes) {
  const encoder = new TextEncoder();
  let out = '';
  let size = 0;
  for (const character of text) {
    size += encoder.encode(character).length;
    if (size > maxBytes) break;
    out += character;
  }
  return out;
}

export function browserAndSystem({ userAgent = '', userAgentData } = {}) {
  const brands = userAgentData?.brands?.map((entry) => entry.brand) ?? [];
  let browser = 'Chromium';
  if (/Firefox\//.test(userAgent)) browser = 'Firefox';
  else if (brands.includes('Microsoft Edge') || /Edg\//.test(userAgent)) browser = 'Edge';
  else if (brands.includes('Brave')) browser = 'Brave';
  else if (brands.includes('Opera') || /OPR\//.test(userAgent)) browser = 'Opera';
  else if (brands.includes('Google Chrome')) browser = 'Chrome';
  let system = null;
  if (/Windows/.test(userAgent)) system = 'Windows';
  else if (/Mac OS X|Macintosh/.test(userAgent)) system = 'macOS';
  else if (/CrOS/.test(userAgent)) system = 'ChromeOS';
  else if (/Android/.test(userAgent)) system = 'Android';
  else if (/Linux/.test(userAgent)) system = 'Linux';
  else if (/BSD/.test(userAgent)) system = 'BSD';
  return { browser, system };
}
