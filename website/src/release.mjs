import { readFile, writeFile } from 'node:fs/promises';
import { setTimeout as delay } from 'node:timers/promises';

export const repo = 'https://github.com/alessioc42/passcatcher';

export function downloadInfo(release) {
  const version = /^v(\d+\.\d+\.\d+)$/.exec(release.tag_name)?.[1];
  if (!version || release.draft || release.prerelease) {
    throw new Error(`Unexpected stable release: ${release.tag_name}`);
  }
  const apk = `PassCatcher-${version}-release.apk`;
  const asset = release.assets.find(item => item.name === apk);
  const url = `${repo}/releases/download/${release.tag_name}/${apk}`;
  if (asset?.state !== 'uploaded' || asset.browser_download_url !== url ||
      !Number.isSafeInteger(asset.size) || asset.size <= 0 ||
      !/^sha256:[a-f0-9]{64}$/.test(asset.digest ?? '')) {
    throw new Error(`Missing or invalid GitHub release asset: ${apk}`);
  }
  return { version, apk, url, sha256: asset.digest.slice(7), sizeKB: Math.round(asset.size / 1000) };
}

export async function latestDownload() {
  // Avoid a GitHub API request on every local page refresh.
  if (!import.meta.env?.DEV) return fetchDownload();
  const file = '.astro/release.json';
  let cached;
  try {
    cached = JSON.parse(await readFile(file, 'utf8'));
    if (Date.now() - cached.timestamp < 600_000) return cached.download;
  } catch {
    // First run or invalid cache.
  }
  try {
    const download = await fetchDownload();
    await writeFile(file, JSON.stringify({ timestamp: Date.now(), download }));
    return download;
  } catch (error) {
    if (!cached?.download) throw error;
    console.warn('Using cached release for local preview:', error.message);
    return cached.download;
  }
}

async function fetchDownload() {
  const { GITHUB_TOKEN, RELEASE_TAG } = process.env;
  // Publication can briefly precede the latest-release update or APK upload.
  for (let attempt = 1; ; attempt++) {
    try {
      const response = await fetch('https://api.github.com/repos/alessioc42/passcatcher/releases/latest', {
        headers: GITHUB_TOKEN ? { Authorization: `Bearer ${GITHUB_TOKEN}` } : {},
        signal: AbortSignal.timeout(15000),
      });
      if (!response.ok) throw new Error(`GitHub Releases API returned ${response.status}`);
      const release = await response.json();
      if (RELEASE_TAG && release.tag_name !== RELEASE_TAG) {
        throw new Error(`Expected latest release ${RELEASE_TAG}, found ${release.tag_name}`);
      }
      return downloadInfo(release);
    } catch (error) {
      if (!RELEASE_TAG || attempt >= 12) throw error;
      console.warn(error.message);
      await delay(10000);
    }
  }
}
