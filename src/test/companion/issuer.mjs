// A fake pass issuer for the browser tests: an HTTPS site on this computer with every kind of download.
import { execFileSync } from 'node:child_process';
import { randomBytes } from 'node:crypto';
import { readFile } from 'node:fs/promises';
import { createServer } from 'node:https';
import { basename, join } from 'node:path';

export const HOSTS = ['issuer.test', 'files.test'];
export const MiB = 1024 * 1024;
/** Part of every filename, link and pass content here. It must never show up in a console. */
export const SECRET = 'SECRETPASS';
const PASS_TYPE = 'application/vnd.apple.pkpass';

/** Enough of a pass for the extension and the harness: a ZIP signature and something unique. */
export const makePass = (size = 512) => Buffer.concat([Buffer.from(`PK\x03\x04${SECRET} title`), randomBytes(size)]);

/** An HTTPS site with a throwaway certificate. `requests` records who asked for what. */
export async function startIssuer(directory) {
  const [keyFile, certFile] = ['key.pem', 'cert.pem'].map((name) => join(directory, name));
  execFileSync('openssl', ['req', '-x509', '-newkey', 'ec', '-pkeyopt', 'ec_paramgen_curve:prime256v1', '-nodes',
    '-days', '1', '-subj', '/CN=issuer.test', '-addext', `subjectAltName=${HOSTS.map((host) => `DNS:${host}`)}`,
    '-keyout', keyFile, '-out', certFile], { stdio: 'ignore' });
  const requests = [];
  const passes = new Map();
  const passAt = (path) => passes.get(path) ?? passes.set(path, makePass()).get(path);
  const LOGIN = '<!doctype html><title>Sign in</title><p>Please sign in.';

  const server = createServer({ key: await readFile(keyFile), cert: await readFile(certFile) }, (request, response) => {
    const path = new URL(request.url, 'https://issuer.test').pathname;
    // fetch() from the extension has no destination; navigations and downloads have one.
    const fromExtension = request.headers['sec-fetch-dest'] === 'empty';
    const used = requests.some((earlier) => earlier.path === path);
    requests.push({ host: request.headers.host.split(':')[0], path, fromExtension });
    const reply = (status, headers, body) => response.writeHead(status, { 'Cache-Control': 'no-store', ...headers }).end(body);
    const page = (body) => reply(200, { 'Content-Type': 'text/html' }, body);
    const file = (body, type = PASS_TYPE, name = null) => reply(200, {
      'Content-Type': type,
      'Content-Length': body.length,
      'Content-Disposition': name ? `attachment; filename="${name}"` : 'attachment',
    }, body);
    const cookie = (name) => (request.headers.cookie ?? '').includes(`${name}=yes`);

    if (path === '/favicon.ico') reply(204, {});
    else if (path === '/site') page('<!doctype html><title>Shop</title>');
    else if (path === '/login') {
      response.setHeader('Set-Cookie', ['session=yes; Secure; HttpOnly; Path=/',
        'strict=yes; Secure; HttpOnly; SameSite=Strict; Path=/']);
      page('<!doctype html><title>Signed in</title>');
    } else if (path === '/get') file(passAt(path)); // Only the content type says what this is.
    else if (path.startsWith('/permission-')) file(passAt(path));
    else if (path === `/ending-${SECRET}.pkpass`) file(passAt(path), 'application/octet-stream', basename(path));
    else if (path === `/other-${SECRET}.zip`) file(passAt(path), 'application/zip', basename(path));
    else if (path === `/other-${SECRET}.pdf`) file(Buffer.from(`%PDF-1.7 ${SECRET}`), 'application/pdf', basename(path));
    else if (path === `/session-${SECRET}.pkpass`) cookie('session') ? file(passAt(path)) : page(LOGIN);
    else if (path === `/strict-${SECRET}.pkpass`) cookie('strict') ? file(passAt(path)) : page(LOGIN);
    else if (path === `/moved-${SECRET}.pkpass`) {
      reply(302, { Location: `https://files.test:${server.address().port}/target-${SECRET}.pkpass` });
    } else if (path === `/target-${SECRET}.pkpass`) file(passAt(path));
    else if (path.startsWith('/post-')) request.method === 'POST' ? file(passAt(path)) : reply(405, {});
    else if (path.startsWith('/once-')) used ? page(LOGIN) : file(passAt(path));
    else if (path === `/wall-${SECRET}.pkpass`) page(LOGIN);
    else if (path === `/huge-${SECRET}.pkpass`) file(makePass(16 * MiB));
    else if (path === `/endless-${SECRET}.pkpass`) {
      response.writeHead(200, { 'Content-Type': PASS_TYPE }); // No length: the extension has to count.
      response.on('error', () => {});
      response.end(makePass(17 * MiB));
    } else if (path.startsWith('/broken-')) { // The connection ends, or hangs until the browser ends it.
      response.writeHead(200, { 'Content-Type': PASS_TYPE, ...(path.includes('length') ? { 'Content-Length': 4096 } : {}) });
      response.write(makePass());
      if (!path.includes('hangs')) setTimeout(() => response.destroy(), 200);
    } else reply(404, { 'Content-Type': 'text/plain' }, 'Not found');
  });
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));

  return {
    requests,
    address: `127.0.0.1:${server.address().port}`,
    passAt,
    /** Decides what a path delivers. */
    offer: (path, bytes) => passes.set(path, bytes),
    url: (path) => `https://issuer.test:${server.address().port}${path}`,
    /** How often the extension itself asked for `path`. */
    fetches: (path) => requests.filter((request) => request.path === path && request.fromExtension).length,
    stop: () => {
      server.closeAllConnections();
      server.close();
    },
  };
}
