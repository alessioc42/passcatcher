// The cases of the test page that need a server. Cloudflare runs this for /test-interactions/get/ only, see
// wrangler.jsonc, and astro.config.mjs runs it for "npm run dev". All else is static. It keeps nothing: a request by a
// script, such as a second download by the extension, counts as the second use of a link.
const PASS = 'application/vnd.apple.pkpass';
const LIMIT = 16 * 1024 * 1024;
const OTHER_SITE = 'https://raw.githubusercontent.com/alessioc42/passcatcher/main/src/test/resources/fixtures/sample_event_ticket.pkpass';

const COMMON = { 'Cache-Control': 'no-store', 'X-Robots-Tag': 'noindex' };

const reply = (status, body, type = 'text/html') => new Response(body, { status, headers: { ...COMMON, 'Content-Type': type } });
const file = (body, name, type = PASS, more = {}) => new Response(body, {
  headers: { ...COMMON, 'Content-Type': type, 'Content-Disposition': `attachment; filename="${name}"`, ...more },
});

function slowly(bytes) {
  const step = Math.ceil(bytes.length / 8);
  let sent = 0;
  return new ReadableStream({
    async pull(controller) {
      await new Promise((resolve) => { setTimeout(resolve, 1000); });
      controller.enqueue(bytes.slice(sent, sent += step));
      if (sent >= bytes.length) controller.close();
    },
  });
}

/** `bytes` and then zeros, in small parts: a worker has little memory. */
function padded(bytes, size) {
  const zeros = new Uint8Array(64 * 1024);
  let sent = 0;
  const body = new ReadableStream({
    pull(controller) {
      const part = sent ? zeros.subarray(0, size - sent) : bytes;
      controller.enqueue(part);
      if ((sent += part.length) >= size) controller.close();
    },
  });
  // Cloudflare only sends the length of a stream that is known to have one.
  return globalThis.FixedLengthStream ? body.pipeThrough(new FixedLengthStream(size)) : body;
}

/** `event` returns the bytes of the sample pass, `again` says that a script asks. */
const answers = {
  ping: () => reply(200, 'ok', 'text/plain'),
  ticket: async ({ event }) => file(await event(), 'ticket.pkpass'),
  download: async ({ event }) => file(await event(), 'event.pkpass', 'application/octet-stream'),
  'once.pkpass': async ({ event, again }) => (again ? reply(410, '<p>This link has been used.') : file(await event(), 'once.pkpass')),
  'members.pkpass': async ({ event, again }) => (again ? reply(200, '<!doctype html><title>Sign in</title><p>Please sign in.') : file(await event(), 'members.pkpass')),
  form: async ({ event, method }) => (method === 'POST' ? file(await event(), 'form.pkpass') : reply(405, '<p>Send the form.')),
  'moved.pkpass': () => Response.redirect(OTHER_SITE, 302),
  'slow.pkpass': async ({ event }) => file(slowly(await event()), 'slow.pkpass'),
  'huge.pkpass': async ({ event }) => {
    const size = LIMIT + 1024;
    return file(padded(await event(), size), 'huge.pkpass', PASS, { 'Content-Length': String(size) });
  },
};

export default {
  async fetch(request, env) {
    const [, name] = /^\/test-interactions\/get\/([^/]+)$/.exec(new URL(request.url).pathname) ?? [];
    if (!Object.hasOwn(answers, name)) return reply(404, '<p>Not found.');
    return answers[name]({
      method: request.method,
      again: request.headers.get('Sec-Fetch-Dest') === 'empty',
      event: async () => new Uint8Array(await (await env.ASSETS.fetch(new URL('../files/event.pkpass', request.url))).arrayBuffer()),
    });
  },
};
