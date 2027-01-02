#!/usr/bin/env bash
set -euo pipefail

# Single release verification & publishing gate:
# 1. Host unit tests + deterministic fixture verification + OpenCV QR/Code128 verification
# 2. Dual clean-build reproducibility check
# 3. Dev instrumentation APK build & device execution (--require-device by default)
# 4. Browser extension: protocol and unit tests, both real browsers, unsigned ZIPs for the stores
# 5. Isolated release APK build (--release) with exact signer cert verification
# 6. Emits toolchain & gate manifest alongside the release APK.

ALLOW_NO_DEVICE=0
if [ "${1:-}" = "--allow-no-device" ]; then
  ALLOW_NO_DEVICE=1
fi

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
MANIFEST="$ROOT/src/main/AndroidManifest.xml"
VERSION_NAME="$(sed -n 's/.*android:versionName="\([^"]*\)".*/\1/p' "$MANIFEST" | head -n 1)"
VERSION_CODE="$(sed -n 's/.*android:versionCode="\([^"]*\)".*/\1/p' "$MANIFEST" | head -n 1)"

echo "=== [1/5] Host tests, fixture integrity & barcode verification ==="
"$ROOT/test.sh"

echo "=== [2/5] Clean-build reproducibility verification ==="
"$ROOT/scripts/verify_reproducible.sh"

echo "=== [3/5] Dev instrumentation build & device verification ==="
DEVICE_VERIFIED="false"
DEVICE_KIND="none"
DEVICE_API=""
DEVICE_REPORT="$(mktemp)"
trap 'rm -f "$DEVICE_REPORT"' EXIT
DEVICE_ARGS=()
if [ "$ALLOW_NO_DEVICE" -eq 0 ]; then DEVICE_ARGS+=(--require-device); fi
PC_DEVICE_REPORT="$DEVICE_REPORT" "$ROOT/test-android.sh" "${DEVICE_ARGS[@]}"
if [ -s "$DEVICE_REPORT" ]; then
  read -r DEVICE_KIND DEVICE_API < "$DEVICE_REPORT"
  DEVICE_VERIFIED="true"
fi

echo "=== [4/5] Browser extension tests & packages ==="
"$ROOT/test-companion.sh"
"$ROOT/test-companion-browser.sh"
python3 "$ROOT/scripts/build_extension.py"

echo "=== [5/5] Building & pinning release APK ==="
"$ROOT/build.sh" --release

REL_APK="$ROOT/dist/release/PassCatcher-${VERSION_NAME}-release.apk"
REL_SHA="$(sha256sum "$REL_APK" | awk '{print $1}')"
SDK="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-$HOME/Android/Sdk}}"
BUILD_TOOLS="$SDK/build-tools/36.1.0"
PLATFORM_JAR="$SDK/platforms/android-36/android.jar"
PLATFORM_SHA="$(sha256sum "$PLATFORM_JAR" | awk '{print $1}')"
CERT_SHA="$("$BUILD_TOOLS/apksigner" verify --verbose --print-certs "$REL_APK" \
  | sed -n 's/^Signer #1 certificate SHA-256 digest:[[:space:]]*\([0-9a-fA-F:]*\)[[:space:]]*$/\1/p' \
  | head -n 1 | tr -d ':' | tr 'A-F' 'a-f')"

MANIFEST_OUT="$ROOT/dist/release/PassCatcher-${VERSION_NAME}-release.manifest.json"
python3 - "$MANIFEST_OUT" "$VERSION_NAME" "$VERSION_CODE" "$REL_SHA" "$CERT_SHA" "$PLATFORM_SHA" "$DEVICE_VERIFIED" "$DEVICE_KIND" "$DEVICE_API" "$ROOT/dist/extension" <<'PY'
import hashlib, json, platform, subprocess, sys
from pathlib import Path
out_path, vname, vcode, apk_sha, cert_sha, plat_sha, dev_ok, device_kind, api, extension = sys.argv[1:]
javac_v = subprocess.check_output(["javac", "-version"], stderr=subprocess.STDOUT, text=True).strip()
py_v = platform.python_version()
data = {
    "applicationId": "dev.alessioc42.passcatcher",
    "versionName": vname,
    "versionCode": int(vcode),
    "apkSha256": apk_sha,
    "signerCertSha256": cert_sha,
    "extensionSha256": {
        target: hashlib.sha256(Path(extension, f"PassCatcher-Companion-{vname}-{target}-unsigned.zip").read_bytes()).hexdigest()
        for target in ("chromium", "firefox")
    },
    "gates": {
        "browserExtension": True,
        "hostTestsAndBarcodes": True,
        "reproducibleCleanBuilds": True,
        "liveDeviceInstrumentation": dev_ok == "true" and device_kind == "physical",
        "androidInstrumentation": dev_ok == "true",
        "instrumentationTarget": device_kind,
        "instrumentationApi": api or None,
    },
    "toolchain": {
        "javac": javac_v,
        "python": py_v,
        "androidPlatformJarSha256": plat_sha,
        "buildToolsVersion": "36.1.0",
        "os": platform.platform(),
    },
}
with open(out_path, "w", encoding="utf-8") as f:
    json.dump(data, f, indent=2)
    f.write("\n")
print("Wrote release manifest:", out_path)
PY

# Local checks without instrumentation must never change the public download.
if [ "$DEVICE_VERIFIED" = true ]; then
  python3 - "$ROOT/website/src" "$MANIFEST_OUT" "$REL_APK" <<'PY'
import json
import sys
from pathlib import Path

site, manifest, apk = map(Path, sys.argv[1:])
release = json.loads(manifest.read_text())
pin = json.loads((site / "signing.json").read_text())["certificateSha256"]
if release["signerCertSha256"] != pin:
    sys.exit("Release certificate differs from the website pin. Refusing to update download.")
metadata = {
    "version": release["versionName"],
    "versionCode": release["versionCode"],
    "sizeBytes": apk.stat().st_size,
    "sha256": release["apkSha256"],
}
target = site / "release.json"
target.write_text(json.dumps(metadata, indent=2) + "\n")
print("Updated website metadata:", target)
PY
fi
