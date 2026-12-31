// Plays the server for the test page, because the site itself is static. It only answers what the visitor clicks.
// Requests of the browser extension or the app never come here. They reach the real site, where some of these files
// do not exist or are a sign-in page, just like at an issuer whose link works once.
const PASS = 'application/vnd.apple.pkpass';
const LIMIT = 16 * 1024 * 1024;
const OTHER_SITE = 'https://raw.githubusercontent.com/alessioc42/passcatcher/main/src/test/resources/fixtures/sample_event_ticket.pkpass';

const file = (body, name, type = PASS) => new Response(body, {
  headers: { 'Content-Type': type, 'Content-Disposition': `attachment; filename="${name}"`, 'Cache-Control': 'no-store' },
});
const event = async () => (await fetch(new URL('files/event.pkpass', registration.scope))).arrayBuffer();
const pause = (millis) => new Promise((resolve) => { setTimeout(resolve, millis); });

const answers = {
  ticket: async () => file(await event(), 'ticket.pkpass'),
  download: async () => file(await event(), 'event.pkpass', 'application/octet-stream'),
  'once.pkpass': async () => file(await event(), 'once.pkpass'),
  'members.pkpass': async () => file(await event(), 'members.pkpass'),
  form: async (request) => (request.method === 'POST' ? file(await event(), 'form.pkpass') : fetch(request)),
  'moved.pkpass': () => Response.redirect(OTHER_SITE, 302),
  'slow.pkpass': async () => {
    const bytes = new Uint8Array(await event());
    const step = Math.ceil(bytes.length / 8);
    let sent = 0;
    return file(new ReadableStream({
      async pull(controller) {
        await pause(1000);
        controller.enqueue(bytes.slice(sent, sent += step));
        if (sent >= bytes.length) controller.close();
      },
    }), 'slow.pkpass');
  },
  'huge.pkpass': async () => file(new Blob([await event(), new Uint8Array(LIMIT)]), 'huge.pkpass'),
};

addEventListener('install', () => skipWaiting());
addEventListener('activate', (activated) => activated.waitUntil(clients.claim()));
addEventListener('fetch', (fetched) => {
  const { request } = fetched;
  const path = new URL(request.url).pathname;
  const name = path.slice(path.lastIndexOf('/') + 1);
  if (request.mode === 'navigate' && Object.hasOwn(answers, name)) fetched.respondWith(answers[name](request));
});
