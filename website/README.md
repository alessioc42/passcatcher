# PassCatcher website

Run `npm ci` and `npm run dev` in this directory with Node 24. After installing dependencies, `npm run build` works offline. Astro imports the app icon and screenshots from the repository’s docs directory.

## Releases

The site reads [release.json](src/release.json) at build time. The Android release gate writes the version, version code, exact byte size and SHA-256 after instrumentation and signing checks. The [certificate fingerprint](src/signing.json) is independently pinned and never generated from an APK.

Use the [publisher](../README.md#publish-a-release) from the repository root. It verifies the versioned public APK before pushing the website metadata to main. A website rebuild does not query the GitHub API or change the advertised release.

## Hosting

For Cloudflare, use Node 24, set the root directory to `website`, the build command to `npm run build` and the output directory to `dist`. The canonical domain is `passcatcher.alessioc42.dev`.
