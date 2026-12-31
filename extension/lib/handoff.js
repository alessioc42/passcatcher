// Turns downloads and links into what lib/transfers.js takes. Pure functions, no browser APIs.

import { baseName, filenameFrom, isPassFileUrl } from './detect.js';

const scheme = (url) => /^([a-z][a-z0-9+.-]*):/i.exec(url ?? '')?.[1].toLowerCase();
const isWeb = (url) => scheme(url) === 'http' || scheme(url) === 'https';

/** For a right-clicked link. Null if the link is not a web link. */
export function linkHandoff(url) {
  if (!isWeb(url)) return null;
  if (!isPassFileUrl(url)) return { kind: 'text', text: url };
  return { kind: 'file', url, filename: filenameFrom(null, url) };
}

/** For something typed or pasted. What is no web link is sent as text, and the phone decides. */
export const typedHandoff = (text) => linkHandoff(text.trim()) ?? { kind: 'text', text: text.trim() };

/** Whether the URL contains the file itself. */
export const isInline = (url) => scheme(url) === 'data';

/** For blob: the URL of the site that made it. */
export const siteOf = (url) => (scheme(url) === 'blob' ? url.slice('blob:'.length) : url);

/**
 * For a caught download. `readable` says that the finished file can be read from disk, which beats everything
 * else: no question, no second request, and it works for links that are used up. Without that and without a
 * url the user has to pick the file.
 */
export function downloadHandoff(item, readable = false) {
  const url = item.finalUrl || item.url;
  return {
    kind: 'file',
    url: isWeb(siteOf(url)) || isInline(url) ? url : null,
    filename: baseName(item.filename),
    downloaded: true,
    download: readable ? item.id : null,
  };
}

/** The origin pattern to request before fetching, or null if there is no site to ask for. No port: Firefox ignores those. */
export function originPattern(url) {
  const site = siteOf(url);
  if (!isWeb(site)) return null;
  try {
    return `${scheme(site)}://${new URL(site).hostname}/*`;
  } catch {
    return null;
  }
}

/** The file: URL of an absolute path as the downloads API reports it. */
export function fileUrl(path) {
  const windows = /^(?:[a-z]:|\\\\)/i.test(path); // Elsewhere a backslash may be part of a name.
  const encoded = (windows ? path.replaceAll('\\', '/') : path).split('/')
    .map((part, i) => (windows && i === 0 ? part : encodeURIComponent(part))).join('/');
  return `file://${encoded.startsWith('//') ? encoded.slice(2) : encoded.startsWith('/') ? encoded : `/${encoded}`}`;
}
