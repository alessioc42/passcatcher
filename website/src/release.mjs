import release from './release.json';

export const repo = 'https://github.com/alessioc42/passcatcher';
export const { version, versionCode, sizeBytes, sha256 } = release;

if (!/^\d+\.\d+\.\d+$/.test(version) || !/^[a-f0-9]{64}$/.test(sha256) ||
    !Number.isSafeInteger(versionCode) || versionCode < 1 ||
    !Number.isSafeInteger(sizeBytes) || sizeBytes < 1) {
  throw new Error('Invalid release.json. Run scripts/release.sh to regenerate it.');
}

export const apk = `PassCatcher-${version}-release.apk`;
export const url = `${repo}/releases/download/v${version}/${apk}`;
export const sizeKB = Math.round(sizeBytes / 1000);
