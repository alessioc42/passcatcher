// Firefox: the viewer uses lib/phones.js in the background page, because it cannot do that itself.
// - A tab that came from a website on the internet may not reach the local network, not even once it shows the viewer.
// - A private window has no access to the list of phones, and keys cannot be passed to it.
// The background page is never private and never was anywhere else.

import { api } from './api.js';
import * as local from './phones.js';
import { CompanionError } from './protocol.js';

const NAME = 'phones';
const KEEP_ALIVE_MILLIS = 10_000;

/** In the background. Each connection is one call, and ends it when it closes. */
export function serve() {
  api.runtime.onConnect.addListener((port) => {
    // Only the viewer may ask, no script in a page of a website.
    if (port.name !== NAME || !port.sender?.url?.startsWith(api.runtime.getURL(''))) return;
    const abort = new AbortController();
    port.onDisconnect.addListener(() => abort.abort());
    const answer = (message) => { if (!abort.signal.aborted) port.postMessage(message); };
    port.onMessage.addListener(async ({ what, args }) => {
      // Firefox stops an idle background after 30 seconds. Calling an extension API restarts that clock.
      const alive = setInterval(() => api.runtime.getPlatformInfo(), KEEP_ALIVE_MILLIS);
      try {
        const options = { signal: abort.signal, connected: () => answer({ connected: true }) };
        answer({ result: await local[what](...args, options) });
      } catch (error) {
        answer({ failed: true, reason: error instanceof CompanionError ? error.reason : null });
      } finally {
        clearInterval(alive);
      }
    });
  });
}

/** In the viewer. */
function call(what, args, { signal, connected } = {}) {
  return new Promise((resolve, reject) => {
    signal?.throwIfAborted();
    const port = api.runtime.connect({ name: NAME });
    const finish = (settle, value) => {
      signal?.removeEventListener('abort', stop);
      port.disconnect();
      settle(value);
    };
    const stop = () => finish(reject, signal.reason);
    signal?.addEventListener('abort', stop);
    port.onMessage.addListener((answer) => {
      if (answer.connected) connected?.();
      else if (!answer.failed) finish(resolve, answer.result);
      else finish(reject, answer.reason ? new CompanionError(answer.reason) : new Error('The list of phones is not available'));
    });
    port.onDisconnect.addListener(() => finish(reject, new Error('The background page is gone')));
    port.postMessage({ what, args });
  });
}

/** The same functions as lib/phones.js. */
export const phones = {
  list: () => call('list', []),
  updateAddress: (id, address) => call('updateAddress', [id, address]),
  remove: (id) => call('remove', [id]),
  connect: (phone, options) => call('connect', [phone], options),
  deliver: (what, options) => call('deliver', [what], options),
};
