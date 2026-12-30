// Turns downloads and links into what lib/transfers.js takes. Pure functions, no browser APIs.

import { baseName, filenameFrom, isPassFileUrl } from './detect.js';

const scheme = (url) => /^([a-z][a-z0-9+.-]*):/i.exec(url ?? '')?.[1].toLowerCase();
const isWeb = (url) => scheme(url) === 'http' || scheme(url) === 'https';

/** For a right-clicked link. Null if the link is not a web link. */
export function linkHandoff(url) {
  if (!isWeb(url)) return null;
  if (!isPassFileUrl(url)) return { kind: 'text', text: url };
  // Only https permissions can be requested, so an http file has to be picked by hand.
  return { kind: 'file', url: scheme(url) === 'https' ? url : null, filename: filenameFrom(null, url) };
}

/** For something typed or pasted. What is no web link is sent as text, and the phone decides. */
export const typedHandoff = (text) => linkHandoff(text.trim()) ?? { kind: 'text', text: text.trim() };

/** For a caught download. A null url means the user has to pick the file. */
export function downloadHandoff(item) {
  const url = item.finalUrl || item.url;
  return { kind: 'file', url: isWeb(url) ? url : null, filename: baseName(item.filename), downloaded: true };
}

/** The origin pattern to request before fetching, or null if the URL cannot be fetched. No port: Firefox ignores those. */
export function originPattern(url) {
  if (scheme(url) !== 'https') return null;
  try {
    return `https://${new URL(url).hostname}/*`;
  } catch {
    return null;
  }
}
