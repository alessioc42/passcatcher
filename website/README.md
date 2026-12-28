# PassCatcher website

Run `npm ci` and `npm run dev` in this directory with Node 24. Run `npm run build` for the static site. Astro imports the app icon and screenshots from the repository’s docs directory.

## Releases

Tag the version-bump commit as `vX.Y.Z`, attach `PassCatcher-X.Y.Z-release.apk` to the GitHub release and publish it as the latest stable release. The website workflow builds the tagged commit on publication. Pushing a tag alone does not trigger a release build. Prereleases are skipped.

Astro fetches the latest stable release from GitHub at build time. The APK name, URL, size and SHA-256 come from the release metadata. The signing certificate fingerprint stays pinned in [index.astro](src/pages/index.astro). Check it with `apksigner verify --print-certs` before publishing.

The release build retries for about two minutes if the latest tag or asset is still pending. If needed, rerun the workflow after the asset is available.

## Hosting

For Cloudflare, use Node 24, set the root directory to `website`, the build command to `npm run build` and the output directory to `dist`. The canonical domain is `passcatcher.alessioc42.dev`.

GitHub Actions uploads the static site as the `passcatcher-website` artifact. Deployment is separate. If Cloudflare builds on push, trigger a fresh deployment after publishing a release so the download section reflects the new APK.
