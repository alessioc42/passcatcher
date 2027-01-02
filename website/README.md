# PassCatcher website

Run `npm ci` and `npm run dev` in this directory with Node 24. After installing dependencies, `npm run build` works offline. Astro imports the app icon and screenshots from the repository’s docs directory.

## Test page

`/test-interactions/` offers made-up passes in every way that the extension and the app handle differently, and says what should happen. It isn't linked from the other pages and asks search engines to ignore it.

To use it on a computer, run `./run-browser.sh` in the repository root. It starts this site and opens the page. With `npm run dev` it is at `http://localhost:4321/test-interactions/`. [A small Worker](worker.js) plays the server for links that work once, sign-in pages, forms and redirects. Cloudflare runs it on the real site, and `npm run dev` runs the same code. Without it, for example with `npm run preview`, those tests are greyed out.

The passes come from the app's test fixtures at build time. [_headers](public/_headers) gives them their content types on Cloudflare.

## Releases

The site reads [release.json](src/release.json) at build time. The Android release gate writes the version, version code, exact byte size and SHA-256 after instrumentation and signing checks. The [certificate fingerprint](src/signing.json) is independently pinned and never generated from an APK.

Use the [publisher](../README.md#publish-a-release) from the repository root. It verifies the versioned public APK before pushing the website metadata to main. A website rebuild does not query the GitHub API or change the advertised release.

## Hosting

Cloudflare Workers Builds deploys `main` and previews pull requests. Use Node 24, set the root directory to `website` and the build command to `npm run build`. [wrangler.jsonc](wrangler.jsonc) has the rest. Try it with `npm run build` and `npx wrangler dev`. The canonical domain is `passcatcher.alessioc42.dev`.
