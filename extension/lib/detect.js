// Decides what counts as a pass (PLAN.md 6.2). Pure functions, no browser APIs.

const PASS_TYPES = new Set([
  'application/vnd.apple.pkpass',
  'application/vnd.apple.pkpasses',
  'application/x-pkpass',
  'application/vnd.apple.order',
  'application/vnd.apple.finance.order',
  'application/vnd.espass-espass+zip',
]);
const PASS_ENDING = /\.(?:pkpass|pkpasses|order|espass)$/i;

function parseWebUrl(url) {
  try {
    const parsed = new URL(url);
    return ['http:', 'https:', 'file:'].includes(parsed.protocol) ? parsed : null;
  } catch {
    return null;
  }
}

function decode(text) {
  try {
    return decodeURIComponent(text);
  } catch {
    return text;
  }
}

/** The last path element of a path or filename, without control or direction characters, or null. */
export function baseName(path) {
  const name = String(path ?? '').split(/[\\/]/).pop().replace(/[\p{Cc}\p{Cf}]/gu, '').trim();
  return name && name !== '.' && name !== '..' ? name : null;
}

export function isPassFileUrl(url) {
  const parsed = parseWebUrl(url);
  return parsed !== null && PASS_ENDING.test(decode(parsed.pathname));
}

export function isPassDownload({ mime, url, finalUrl, filename } = {}) {
  const type = String(mime ?? '').split(';')[0].trim().toLowerCase();
  return PASS_TYPES.has(type) || PASS_ENDING.test(baseName(filename) ?? '') || isPassFileUrl(url) || isPassFileUrl(finalUrl);
}

/**
 * For the answer to a navigation: whether it is a pass that would be downloaded. A site that answers a pass address
 * with a page, for example to sign in, wants that page to be seen.
 */
export function isPassResponse({ status, type, disposition, url }) {
  if (status !== 200 || /^\s*(?:text\/html|application\/xhtml)/i.test(type ?? '')) return false;
  return isPassDownload({ mime: type, url, filename: filenameFrom(disposition, null) });
}

/** The server's filename if it sent one, else the last element of the URL path. May return null. */
export function filenameFrom(contentDisposition, url) {
  const header = String(contentDisposition ?? '');
  // RFC 6266: the extended form wins over the plain one.
  const extended = /(?:^|;)\s*filename\*\s*=\s*([\w-]+)'[^']*'([^;]+)/i.exec(header);
  if (extended && /^utf-8$/i.test(extended[1])) {
    const name = baseName(decode(extended[2].trim()));
    if (name) return name;
  }
  const plain = /(?:^|;)\s*filename\s*=\s*(?:"((?:\\.|[^"\\])*)"|([^;]+))/i.exec(header);
  if (plain) {
    const name = baseName(plain[1] !== undefined ? plain[1].replace(/\\(.)/g, '$1') : plain[2]);
    if (name) return name;
  }
  const parsed = parseWebUrl(url);
  return parsed ? baseName(decode(parsed.pathname.split('/').pop())) : null;
}

export function looksLikeZip(bytes) {
  return bytes?.length >= 4 && bytes[0] === 0x50 && bytes[1] === 0x4b
    && [0x03, 0x05, 0x07].includes(bytes[2]) && [0x04, 0x06, 0x08].includes(bytes[3]);
}
