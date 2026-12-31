// Fetches, waits and sends, independent of any window. A pass lives only in memory, for at most 15 minutes.
// No browser APIs here: background.js passes in what is needed.

import { looksLikeZip } from './detect.js';
import { isInline, originPattern, siteOf } from './handoff.js';
import { CompanionError, MAX_ARCHIVE_BYTES, newTransferId } from './protocol.js';

export const KEEP_MILLIS = 15 * 60_000;
const RETRY_MILLIS = 2000;
const FETCH_TIMEOUT_MILLIS = 60_000;
// The hello request gives up after 5 s. An attempt that runs longer is uploading.
const UPLOADING_MILLIS = 5500;
const MAX_ITEMS = 10;
/** What needs neither access to a site nor the user's help: a file on disk, or one inside its URL. */
const isDirect = (item) => item.download !== null || isInline(item.url);
const BUSY = ['asking', 'fetching', 'sending', 'waiting'];

/**
 * An item goes from `idle` through `asking` (for access to the site), `fetching`, `sending` and `waiting`
 * (for the phone) to `sent`, or ends in `pick` (the user has to choose the file) or `error`.
 */
export class Transfers {
  #items = [];
  #phones = [];
  #phonesLoaded = false;
  #nextId = Date.now(); // Ids of an earlier run of the background must not come back.

  /**
   * `changed` is called after every change, `hasAccess(origin)` tells whether a site may be fetched and
   * `readDownload(id, ...)` reads a finished download from disk.
   */
  constructor({ send, fetchPass, readDownload, listPhones, hasAccess, changed, expired }) {
    Object.assign(this, { send, fetchPass, readDownload, listPhones, hasAccess, changed, expired });
  }

  get size() {
    return this.#items.length;
  }

  /** How many have not been sent yet. */
  get unsent() {
    return this.#items.filter(({ state }) => state !== 'sent').length;
  }

  // ---- What there is ----

  /** Everything a window needs to show. Never links or content, only their site and filename. */
  snapshot() {
    return {
      items: this.#items.map((item) => ({
        id: item.id,
        kind: item.kind,
        host: item.host,
        filename: item.filename,
        downloaded: item.downloaded,
        ready: item.kind === 'text' || item.bytes !== null || isDirect(item),
        origin: item.bytes || isDirect(item) ? null : item.origin,
        state: item.state,
        reason: item.reason,
        phoneId: this.#phoneFor(item)?.id ?? null,
      })),
      phones: this.#phones.map(({ id, name, address, createdAt }) => ({ id, name, address, createdAt })),
      phonesLoaded: this.#phonesLoaded,
    };
  }

  #find(id) {
    return this.#items.find((item) => item.id === id);
  }

  /** The phone paired last, unless the user chose one or a transfer has already begun. */
  #phoneFor(item) {
    return item.phoneId ? this.#phones.find((phone) => phone.id === item.phoneId) : this.#phones.at(-1);
  }

  #set(item, state, reason = '') {
    item.state = state;
    item.reason = reason;
    this.changed();
  }

  // ---- Adding and removing ----

  /** `content` is a handoff from handoff.js, or a file as `{kind: 'file', bytes, filename}`. Returns its id. */
  add(content) {
    // What has been sent is only kept for "Send again", which is over once something new comes.
    for (const item of this.#items.filter(({ state }) => state === 'sent')) this.#drop(item);
    if (this.#items.length >= MAX_ITEMS) {
      const oldest = this.#items.find(({ state }) => !BUSY.includes(state));
      if (oldest) this.#drop(oldest);
    }
    const origin = originPattern(content.url);
    const item = {
      id: (this.#nextId += 1),
      kind: content.kind,
      text: content.text ?? null,
      url: origin || isInline(content.url) ? content.url : null,
      download: content.download ?? null,
      origin,
      host: hostOf(content.url ?? content.text),
      filename: content.filename ?? null,
      downloaded: content.downloaded === true,
      bytes: content.bytes ?? null,
      phoneId: null,
      job: null,
    };
    item.expiry = setTimeout(() => {
      const { state } = item;
      this.#drop(item);
      if (state !== 'sent') this.expired();
      this.changed();
    }, KEEP_MILLIS);
    this.#items.push(item);
    this.#rest(item);
    return item.id;
  }

  /** The user chose the file for something that could not be fetched, or just a file. Returns the item's id. */
  addFile(id, bytes, filename) {
    if (!looksLikeZip(bytes) || bytes.length > MAX_ARCHIVE_BYTES) return null;
    const item = this.#find(id);
    const open = ['idle', 'pick', 'asking', 'error'].includes(item?.state);
    if (!open || item.kind !== 'file') return this.add({ kind: 'file', bytes, filename });
    Object.assign(item, { bytes, filename: filename ?? item.filename, url: null, origin: null, download: null });
    this.#rest(item);
    return id;
  }

  remove(id) {
    const item = this.#find(id);
    if (!item) return;
    this.#drop(item);
    this.changed();
  }

  #drop(item) {
    this.#abandon(item);
    clearTimeout(item.expiry);
    item.bytes = null;
    this.#items = this.#items.filter((other) => other !== item);
  }

  /** The resting state for what the item has. */
  #rest(item, reason = '') {
    if (item.kind === 'file' && !item.bytes && !item.url && item.download === null) this.#set(item, 'pick', 'no_url');
    else this.#set(item, 'idle', reason);
  }

  // ---- Fetching ----

  /**
   * The user clicked Send, with `phoneId` on screen. The window asks the browser for access to the site in the
   * same click.
   */
  async start(id, phoneId) {
    const item = this.#find(id);
    const phone = item && (phoneId ? this.#phones.find((entry) => entry.id === phoneId) : this.#phoneFor(item));
    if (!phone || !['idle', 'pick', 'asking'].includes(item.state)) return;
    item.phoneId = phone.id; // From now on it never moves to another phone by itself.
    if (item.kind === 'text' || item.bytes) {
      this.#deliver(item, newTransferId());
    } else if (isDirect(item)) {
      await this.#fetch(item);
    } else if (item.url) {
      this.#set(item, 'asking');
      await this.#continueWithAccess(item);
    } else {
      this.#set(item, 'pick', 'no_url');
    }
  }

  /** Access may have been granted after the window had closed. */
  async accessGranted() {
    await Promise.all(this.#items.filter(({ state }) => state === 'asking').map((item) => this.#continueWithAccess(item)));
  }

  accessDenied(origin) {
    for (const item of this.#items) {
      if (item.state === 'asking' && item.origin === origin) this.#set(item, 'pick', 'denied');
    }
  }

  async #continueWithAccess(item) {
    const granted = await this.hasAccess(item.origin).catch(() => false);
    if (granted && item.state === 'asking' && this.#items.includes(item)) await this.#fetch(item);
  }

  async #fetch(item) {
    const job = { abort: new AbortController() };
    item.job = job;
    this.#set(item, 'fetching');
    try {
      const signal = AbortSignal.any([job.abort.signal, AbortSignal.timeout(FETCH_TIMEOUT_MILLIS)]);
      const { bytes, filename } = item.download !== null
        ? await this.readDownload(item.download, { maxBytes: MAX_ARCHIVE_BYTES, signal })
        : await this.fetchPass(item.url, { maxBytes: MAX_ARCHIVE_BYTES, signal });
      if (item.job !== job) return;
      item.bytes = bytes;
      item.filename = filename ?? item.filename;
    } catch (error) {
      if (item.job !== job) return;
      item.job = null;
      const moved = item.download !== null && (error.reason ?? 'fetch') === 'fetch';
      item.download = null;
      if (moved) { // The file is no longer where it was. The site may still have it.
        this.#rest(item);
        return;
      }
      // Some links work once. The URL is not tried again.
      item.url = null;
      item.origin = null;
      this.#set(item, 'pick', error.reason ?? 'fetch');
      return;
    }
    this.#deliver(item, newTransferId());
  }

  // ---- Sending ----

  retry(id) {
    const item = this.#find(id);
    if (item?.state === 'error' && item.transferId) this.#deliver(item, item.transferId);
  }

  /** A new transfer, because the phone ignores one that it already had. */
  again(id) {
    const item = this.#find(id);
    if (item?.state !== 'sent') return;
    if (item.phoneId) this.#deliver(item, newTransferId());
    else this.#rest(item); // That phone was removed. The user first sees which one it would be now.
  }

  cancel(id) {
    const item = this.#find(id);
    if (!item || !BUSY.includes(item.state)) return;
    this.#abandon(item);
    this.#rest(item, 'cancelled');
  }

  #abandon(item) {
    if (!item.job) return;
    clearTimeout(item.job.timer);
    item.job.abort.abort();
    item.job = null;
  }

  #deliver(item, transferId) {
    this.#abandon(item);
    item.transferId = transferId;
    item.job = { abort: new AbortController(), running: false, timer: undefined };
    this.#attempt(item);
  }

  /** One try. Never runs twice at once for the same transfer. */
  async #attempt(item) {
    const { job } = item;
    if (!job || job.running) return;
    clearTimeout(job.timer);
    const phone = this.#phoneFor(item);
    if (!phone) {
      this.#abandon(item);
      item.phoneId = null;
      this.#rest(item);
      return;
    }
    job.running = true;
    // While waiting, the state stays put unless the attempt gets as far as uploading.
    const uploading = item.state === 'waiting'
      ? setTimeout(() => { if (item.job === job) this.#set(item, 'sending'); }, UPLOADING_MILLIS) : undefined;
    if (item.state !== 'waiting') this.#set(item, 'sending');

    const content = item.kind === 'text' ? { text: item.text } : { bytes: item.bytes, filename: item.filename };
    let outcome;
    try {
      outcome = await this.send({
        ...content, address: phone.address, key: phone.key, transferId: item.transferId, signal: job.abort.signal,
      });
    } catch (error) {
      outcome = error instanceof CompanionError ? error.reason : 'protocol';
    }
    clearTimeout(uploading);
    job.running = false;
    if (item.job !== job) return;

    if (outcome === 'received') {
      item.job = null;
      this.#set(item, 'sent');
    } else if (outcome === 'unreachable' || outcome === 'busy') {
      job.timer = setTimeout(() => this.#attempt(item), RETRY_MILLIS);
      if (item.state !== 'waiting' || item.reason !== outcome) this.#set(item, 'waiting', outcome);
    } else {
      item.job = null;
      this.#set(item, 'error', ['unrecognized', 'too_large', 'unsupported'].includes(outcome) ? outcome : 'protocol');
    }
  }

  // ---- Phones ----

  choosePhone(id, phoneId) {
    const item = this.#find(id);
    if (!item || item.state === 'sending' || !this.#phones.some((phone) => phone.id === phoneId)) return;
    const moved = item.phoneId !== phoneId;
    item.phoneId = phoneId;
    this.changed();
    // An attempt may be on its way to the other phone.
    if (moved && item.state === 'waiting') this.#deliver(item, newTransferId());
    // What went wrong was about the other phone, and so was the transfer id.
    if (moved && item.state === 'error') this.#rest(item);
  }

  /** Reads the phones again after a change. `paired` is true if one has just been added. */
  async loadPhones(paired = false) {
    const before = new Map(this.#phones.map(({ id, address }) => [id, address]));
    this.#phones = await this.listPhones();
    this.#phonesLoaded = true;
    for (const item of this.#items) {
      if (item.phoneId && !this.#phoneFor(item)) {
        // The phone was removed. What was on its way must not go to another one by itself.
        item.phoneId = null;
        if (BUSY.includes(item.state) || item.state === 'error') {
          this.#abandon(item);
          this.#rest(item);
        }
      } else if (paired && !BUSY.includes(item.state)) {
        item.phoneId = null; // The phone that was just paired is the one the user wants.
        if (item.state === 'error') this.#rest(item);
      } else if (item.state === 'waiting' && before.get(item.phoneId) !== this.#phoneFor(item).address) {
        this.#deliver(item, item.transferId); // An attempt at the old address would only time out.
      }
    }
    this.changed();
  }
}

function hostOf(url) {
  try {
    return new URL(siteOf(url)).hostname || null;
  } catch {
    return null;
  }
}
