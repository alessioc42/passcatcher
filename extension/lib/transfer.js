// Sends one pass to one phone and waits until the phone takes it. No browser APIs here.

import { CompanionError, newTransferId } from './protocol.js';

const RETRY_MILLIS = 2000;
// A phone that listens answers at once. Without an answer by then, the user has something to do.
const ANSWER_MILLIS = 1000;

/** `state` is `idle`, `sending`, `waiting` (for the phone), `sent` or `error`. `reason` tells more. */
export class Transfer {
  state = 'idle';
  reason = '';
  #job = null;
  #id = null;

  /** `send` is deliver() of lib/phones.js. `changed` is called after every change. */
  constructor({ send, changed }) {
    Object.assign(this, { send, changed });
  }

  get busy() {
    return this.#job !== null;
  }

  #set(state, reason = '') {
    if (this.state === state && this.reason === reason) return;
    this.state = state;
    this.reason = reason;
    this.changed();
  }

  /** `content` is `{text}` or `{bytes, filename}`, `phone` is for `send`. Whatever was going on ends. */
  start(content, phone) {
    this.#id = newTransferId(); // The phone ignores one that it already had.
    this.#run(content, phone);
  }

  /** The same transfer again, for example at another address. The phone takes it only once. */
  resume(content, phone) {
    this.#run(content, phone);
  }

  stop() {
    this.#abandon();
    this.#set('idle');
  }

  /** Browsers slow down the timers of hidden pages. Call this when the page is seen again. */
  wake() {
    if (this.#job) this.#attempt(this.#job);
  }

  #abandon() {
    if (!this.#job) return;
    clearTimeout(this.#job.timer);
    this.#job.abort.abort();
    this.#job = null;
  }

  #run(content, phone) {
    this.#abandon();
    this.#job = { content, phone, abort: new AbortController(), running: false, timer: undefined };
    this.#attempt(this.#job);
  }

  /** One try. Never runs twice at once. */
  async #attempt(job) {
    if (job.running) return;
    clearTimeout(job.timer);
    job.running = true;
    const change = (...state) => { if (this.#job === job) this.#set(...state); };
    // While waiting, the state stays put until the phone answers.
    const silent = this.state === 'waiting' ? undefined : setTimeout(change, ANSWER_MILLIS, 'waiting', 'unreachable');
    if (this.state !== 'waiting') this.#set('sending');
    const connected = () => {
      clearTimeout(silent);
      change('sending');
    };
    let outcome;
    try {
      outcome = await this.send({
        ...job.content, phone: job.phone, transferId: this.#id,
      }, { signal: job.abort.signal, connected });
    } catch (error) {
      outcome = error instanceof CompanionError ? error.reason : 'protocol';
    }
    clearTimeout(silent);
    job.running = false;
    if (this.#job !== job) return;
    if (outcome === 'unreachable' || outcome === 'busy') {
      job.timer = setTimeout(() => this.#attempt(job), RETRY_MILLIS);
      this.#set('waiting', outcome);
      return;
    }
    this.#job = null;
    if (outcome === 'received') this.#set('sent');
    else this.#set('error', ['unrecognized', 'too_large', 'unsupported'].includes(outcome) ? outcome : 'protocol');
  }
}
