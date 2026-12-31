import { readFileSync } from 'node:fs';
import { Readable } from 'node:stream';
import { defineConfig } from 'astro/config';
import { onRequest } from './functions/test-interactions/get/[name].js';

const SAMPLE = new URL('../src/test/resources/fixtures/sample_event_ticket.pkpass', import.meta.url);

/** Runs the function of the test page during development, as Cloudflare does for the real site. */
const testPageServer = {
  name: 'test-page-server',
  configureServer(server) {
    server.middlewares.use('/test-interactions/get/', async (incoming, outgoing) => {
      const url = new URL(incoming.originalUrl, `http://${incoming.headers.host}`);
      const response = await onRequest({
        request: new Request(url, { method: incoming.method, headers: { 'Sec-Fetch-Dest': incoming.headers['sec-fetch-dest'] ?? '' } }),
        params: { name: url.pathname.split('/').pop() },
        env: { ASSETS: { fetch: async () => new Response(readFileSync(SAMPLE)) } },
      });
      outgoing.writeHead(response.status, Object.fromEntries(response.headers));
      if (response.body) Readable.fromWeb(response.body).on('error', () => outgoing.destroy()).pipe(outgoing);
      else outgoing.end();
    });
  },
};

export default defineConfig({
  site: 'https://passcatcher.alessioc42.dev',
  vite: { plugins: [testPageServer], server: { fs: { allow: ['.', '../docs'] } } },
});
