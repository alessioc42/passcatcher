#!/usr/bin/env bash
set -euo pipefail

# Verifies clean-build reproducibility by building two independent release APKs into separate
# scratch directories and asserting identical SHA-256 digests.
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
TMP_BASE="$(mktemp -d)"
cleanup() { rm -rf "$TMP_BASE"; }
trap cleanup EXIT

(umask 022; "$ROOT/build.sh" --release --work-dir "$TMP_BASE/work1" --out-dir "$TMP_BASE/out1" >/dev/null)
(umask 077; "$ROOT/build.sh" --release --work-dir "$TMP_BASE/work2" --out-dir "$TMP_BASE/out2" >/dev/null)
(umask 022; python3 "$ROOT/scripts/build_extension.py" --work-dir "$TMP_BASE/ext-work1" --out-dir "$TMP_BASE/ext1" >/dev/null)
(umask 077; python3 "$ROOT/scripts/build_extension.py" --work-dir "$TMP_BASE/ext-work2" --out-dir "$TMP_BASE/ext2" >/dev/null)
if ! diff -r "$TMP_BASE/ext1" "$TMP_BASE/ext2"; then
  echo "ERROR: Extension builds are NOT reproducible!" >&2
  exit 1
fi
echo "Extension ZIPs are identical across two builds"

APK1="$(find "$TMP_BASE/out1" -maxdepth 1 -name 'PassCatcher-*.apk' | head -n 1)"
APK2="$(find "$TMP_BASE/out2" -maxdepth 1 -name 'PassCatcher-*.apk' | head -n 1)"

SHA1="$(sha256sum "$APK1" | awk '{print $1}')"
SHA2="$(sha256sum "$APK2" | awk '{print $1}')"

echo "Clean build 1 SHA-256: $SHA1"
echo "Clean build 2 SHA-256: $SHA2"
if [ "$SHA1" != "$SHA2" ]; then
  echo "ERROR: Clean builds are NOT reproducible!" >&2
  exit 1
fi
echo "REPRODUCIBLE BUILD VERIFIED (identical SHA-256 across two independent clean builds)"
