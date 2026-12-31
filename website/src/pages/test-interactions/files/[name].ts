// The files of the test page, taken from the test fixtures of the app. sw.js adds the cases that need a server.
import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import type { APIRoute } from 'astro';

const PASS = 'application/vnd.apple.pkpass';
// Astro runs in website/.
const fixture = (name: string) => readFileSync(join(process.cwd(), '../src/test/resources/fixtures', name));
const event = () => fixture('sample_event_ticket.pkpass');

const files: Record<string, [string, () => Uint8Array]> = {
  'event.pkpass': [PASS, event],
  'bundle.pkpasses': ['application/vnd.apple.pkpasses', () => fixture('sample_bundle.pkpasses')],
  'order.order': ['application/vnd.apple.order', () => fixture('sample_apple.order')],
  'train.espass': ['application/vnd.espass-espass+zip', () => fixture('sample_train.espass')],
  ticket: [PASS, event],
  download: ['application/octet-stream', event],
  'slow.pkpass': [PASS, event],
  'tickets.zip': ['application/zip', event],
  'broken.pkpass': [PASS, () => new TextEncoder().encode('This is not a pass.\n')],
  // What a site sends to anyone but the visitor who is signed in.
  'members.pkpass': ['text/html', () => new TextEncoder().encode('<!doctype html><title>Sign in</title><p>Please sign in.</p>\n')],
};

export const getStaticPaths = () => Object.keys(files).map((name) => ({ params: { name } }));

export const GET: APIRoute = ({ params }) => {
  const [type, bytes] = files[params.name!];
  return new Response(bytes() as BodyInit, { headers: { 'Content-Type': type } });
};
