// The ways to get the bytes of a pass that is not at hand yet.

import { api } from './api.js';
import { looksLikeZip } from './detect.js';
import { PassFileError, fetchPass } from './fetchpass.js';
import { fileUrl, originPattern } from './handoff.js';
import { MAX_ARCHIVE_BYTES } from './protocol.js';

const maxBytes = MAX_ARCHIVE_BYTES;

/** Chromium: waits for the download to finish, then reads the file. Never touches any other file. */
export async function readDownload(id, signal) {
  for (;;) {
    signal.throwIfAborted();
    const [item] = await api.downloads.search({ id });
    if (!item || item.state === 'interrupted') throw new PassFileError('fetch');
    if (item.state === 'complete') {
      if (item.fileSize > maxBytes) throw new PassFileError('too_large');
      return fetchPass(fileUrl(item.filename), { maxBytes, signal });
    }
    await new Promise((resolve) => setTimeout(resolve, 250));
  }
}

/** Runs in a page of the site: only that can read what it has made. Returns base64, the size if too large, or null. */
async function readInPage(url, limit) {
  try {
    const blob = await (await fetch(url)).blob();
    if (blob.size > limit) return blob.size;
    return await new Promise((resolve) => {
      const reader = new FileReader();
      reader.onload = () => resolve(reader.result.slice(reader.result.indexOf(',') + 1));
      reader.onerror = () => resolve(null);
      reader.readAsDataURL(blob);
    });
  } catch {
    return null; // Made by another tab, or already deleted.
  }
}

/** A file that a page has made itself. Works as long as the page is open and has not deleted it. */
async function readBlob(url, signal) {
  for (const tab of await api.tabs.query({ url: originPattern(url) })) {
    const results = await api.scripting.executeScript({
      target: { tabId: tab.id, allFrames: true }, func: readInPage, args: [url, maxBytes],
    }).catch(() => []);
    signal.throwIfAborted();
    const found = results.map(({ result }) => result).find((result) => typeof result === 'string' || result > 0);
    if (typeof found === 'number') throw new PassFileError('too_large');
    if (found === undefined) continue;
    const bytes = Uint8Array.from(atob(found), (character) => character.charCodeAt(0));
    if (!looksLikeZip(bytes)) throw new PassFileError('not_zip');
    return { bytes, filename: null };
  }
  throw new PassFileError('fetch');
}

/** From the site, which must be allowed. Some links work once, so this is never tried twice. */
export const readUrl = (url, signal) => (url.startsWith('blob:') ? readBlob(url, signal) : fetchPass(url, { maxBytes, signal }));
