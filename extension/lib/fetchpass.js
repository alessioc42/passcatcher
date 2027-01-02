import { filenameFrom, looksLikeZip } from './detect.js';

/** `reason` is `fetch`, `not_zip` or `too_large`. */
export class PassFileError extends Error {
  constructor(reason) {
    super(reason);
    this.name = 'PassFileError';
    this.reason = reason;
  }
}

async function readLimited(response, maxBytes) {
  if (Number(response.headers.get('content-length')) > maxBytes) {
    await response.body?.cancel();
    throw new PassFileError('too_large');
  }
  const reader = response.body.getReader();
  const chunks = [];
  let size = 0;
  for (;;) {
    const { done, value } = await reader.read();
    if (done) break;
    size += value.length;
    if (size > maxBytes) {
      await reader.cancel();
      throw new PassFileError('too_large');
    }
    chunks.push(value);
  }
  const bytes = new Uint8Array(size);
  let offset = 0;
  for (const chunk of chunks) {
    bytes.set(chunk, offset);
    offset += chunk.length;
  }
  return bytes;
}

/** Downloads a pass once, with the user's cookies. Some links only work once, so never call this in a loop. */
export async function fetchPass(url, { maxBytes, signal }) {
  let response;
  let bytes;
  try {
    response = await fetch(url, { credentials: 'include', cache: 'no-store', signal });
    if (!response.ok) {
      await response.body?.cancel();
      throw new PassFileError('fetch');
    }
    bytes = await readLimited(response, maxBytes);
  } catch (error) {
    throw error instanceof PassFileError ? error : new PassFileError('fetch');
  }
  if (!looksLikeZip(bytes)) throw new PassFileError('not_zip');
  return { bytes, filename: filenameFrom(response.headers.get('content-disposition'), null) };
}
