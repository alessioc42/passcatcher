#!/usr/bin/env bash
set -euo pipefail

# Single release verification & publishing gate:
# 1. Host unit tests + deterministic fixture verification + OpenCV QR/Code128 verification
# 2. Dual clean-build reproducibility check
# 3. Dev instrumentation APK build & device execution (--require-device by default)
# 4. Isolated release APK build (--release) with exact signer cert verification
# 5. Emits toolchain & gate manifest alongside the release APK.

ALLOW_NO_DEVICE=0
if [ "${1:-}" = "--allow-no-device" ]; then
  ALLOW_NO_DEVICE=1
fi

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
MANIFEST="$ROOT/src/main/AndroidManifest.xml"
VERSION_NAME="$(sed -n 's/.*android:versionName="\([^"]*\)".*/\1/p' "$MANIFEST" | head -n 1)"
VERSION_CODE="$(sed -n 's/.*android:versionCode="\([^"]*\)".*/\1/p' "$MANIFEST" | head -n 1)"

echo "=== [1/4] Host tests, fixture integrity & barcode verification ==="
"$ROOT/test.sh"

echo "=== [2/4] Clean-build reproducibility verification ==="
"$ROOT/scripts/verify_reproducible.sh"

echo "=== [3/4] Dev instrumentation build & device verification ==="
DEVICE_VERIFIED="false"
DEVICE_KIND="none"
DEVICE_API=""
if [ "$ALLOW_NO_DEVICE" -eq 1 ]; then
  "$ROOT/test-android.sh"
else
  "$ROOT/test-android.sh" --require-device
  DEVICE_VERIFIED="true"
  ADB="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-$HOME/Android/Sdk}}/platform-tools/adb"
  DEVICE_KIND="physical"
  if [ "$("$ADB" shell getprop ro.kernel.qemu | tr -d '\r')" = 1 ]; then DEVICE_KIND="emulator"; fi
  DEVICE_API="$("$ADB" shell getprop ro.build.version.sdk | tr -d '\r')"
fi

echo "=== [4/4] Building & pinning release APK ==="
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
python3 - "$MANIFEST_OUT" "$VERSION_NAME" "$VERSION_CODE" "$REL_SHA" "$CERT_SHA" "$PLATFORM_SHA" "$DEVICE_VERIFIED" "$DEVICE_KIND" "$DEVICE_API" <<'PY'
import json, platform, subprocess, sys
out_path, vname, vcode, apk_sha, cert_sha, plat_sha, dev_ok, device_kind, api = sys.argv[1:]
javac_v = subprocess.check_output(["javac", "-version"], stderr=subprocess.STDOUT, text=True).strip()
py_v = platform.python_version()
data = {
    "applicationId": "dev.alessioc42.passcatcher",
    "versionName": vname,
    "versionCode": int(vcode),
    "apkSha256": apk_sha,
    "signerCertSha256": cert_sha,
    "gates": {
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
