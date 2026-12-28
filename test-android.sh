#!/usr/bin/env bash
set -euo pipefail

REQUIRE_DEVICE=0
if [ "${1:-}" = "--require-device" ]; then
  REQUIRE_DEVICE=1
fi

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SDK="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-$HOME/Android/Sdk}}"
BUILD_TOOLS="$SDK/build-tools/36.1.0"
PLATFORM_JAR="$SDK/platforms/android-36/android.jar"
MANIFEST="$ROOT/src/main/AndroidManifest.xml"

VERSION_NAME="$(sed -n 's/.*android:versionName="\([^"]*\)".*/\1/p' "$MANIFEST" | head -n 1)"
VERSION_CODE="$(sed -n 's/.*android:versionCode="\([^"]*\)".*/\1/p' "$MANIFEST" | head -n 1)"

mkdir -p "$ROOT/build"
WORK="$(mktemp -d "$ROOT/build/pc-inst.XXXXXX")"
cleanup() { rm -rf "$WORK"; }
trap cleanup EXIT

APP_CLASSES="$WORK/app-classes"
# Build ONLY the isolated dev APK (dev.alessioc42.passcatcher.dev, dev-only key — never touches release!)
"$ROOT/build.sh" --export-classes-dir "$APP_CLASSES"

DEV_DIST="$ROOT/dist/dev"
MAIN_APK="$DEV_DIST/PassCatcher-${VERSION_NAME}-dev.apk"
OUT_TEST_APK="$DEV_DIST/PassCatcher-${VERSION_NAME}-androidTest.apk"

if [ ! -f "$MAIN_APK" ]; then
  echo "ERROR: Expected dev APK not found: $MAIN_APK" >&2
  exit 1
fi

BADGING="$("$BUILD_TOOLS/aapt2" dump badging "$MAIN_APK")"
echo "$BADGING" | grep -q "name='dev.alessioc42.passcatcher.dev'"
echo "$BADGING" | grep -q "versionCode='$VERSION_CODE'"
echo "$BADGING" | grep -q "versionName='$VERSION_NAME'"

KEYSTORE_DIR="${PASSCATCHER_KEYSTORE_DIR:-${XDG_DATA_HOME:-$HOME/.local/share}/passcatcher-signing}"
KEYSTORE="${PASSCATCHER_DEV_KEYSTORE:-$KEYSTORE_DIR/passcatcher-dev-only.jks}"
PASS_FILE="${PASSCATCHER_DEV_PASS_FILE:-$KEYSTORE_DIR/.dev-only-pass}"
KEY_ALIAS="${PASSCATCHER_DEV_KEY_ALIAS:-passcatcher-dev}"

mkdir -p "$WORK/classes" "$WORK/dex"

echo "[1/4] Linking instrumentation manifest (targetPackage=dev.alessioc42.passcatcher.dev)..."
"$BUILD_TOOLS/aapt2" link \
  -o "$WORK/test.unsigned.apk" \
  -I "$PLATFORM_JAR" \
  --manifest "$ROOT/src/androidTest/AndroidManifest.xml"

echo "[2/4] Compiling instrumentation tests against dev app classes..."
javac --release 11 -Xlint:deprecation \
  -classpath "$PLATFORM_JAR:$APP_CLASSES" \
  -d "$WORK/classes" \
  "$ROOT/src/androidTest/java/dev/alessioc42/passcatcher/PassCatcherTestRunner.java"

echo "[3/4] Converting test classes to DEX..."
mapfile -d '' TEST_CLASSES < <(find "$WORK/classes" -name '*.class' -print0 | sort -z)
JAVA_OPTS="-Xmx256m" "$BUILD_TOOLS/d8" \
  --min-api 31 \
  --lib "$PLATFORM_JAR" \
  --classpath "$APP_CLASSES" \
  --output "$WORK/dex" \
  "${TEST_CLASSES[@]}"

echo "[4/4] Packaging & signing instrumentation APK with dev-only key..."
cp "$WORK/test.unsigned.apk" "$WORK/test.apk"
(cd "$WORK/dex" && zip -q -X -j "$WORK/test.apk" classes.dex)
"$BUILD_TOOLS/zipalign" -f -p 4 "$WORK/test.apk" "$WORK/test.aligned.apk"

"$BUILD_TOOLS/apksigner" sign \
  --ks "$KEYSTORE" \
  --ks-key-alias "$KEY_ALIAS" \
  --ks-pass "file:$PASS_FILE" \
  --v1-signing-enabled false \
  --v2-signing-enabled true \
  --v3-signing-enabled true \
  --out "$OUT_TEST_APK" \
  "$WORK/test.aligned.apk"

"$BUILD_TOOLS/apksigner" verify "$OUT_TEST_APK"
MAIN_SHA="$(sha256sum "$MAIN_APK" | awk '{print $1}')"
echo "Built instrumentation APK: $OUT_TEST_APK (for dev.alessioc42.passcatcher.dev v$VERSION_NAME/$VERSION_CODE, SHA-256 $MAIN_SHA)"

if "$SDK/platform-tools/adb" get-state >/dev/null 2>&1; then
  DEV_MODEL="$("$SDK/platform-tools/adb" shell getprop ro.product.model 2>/dev/null | tr -d '\r')"
  DEV_OS="$("$SDK/platform-tools/adb" shell getprop ro.build.display.id 2>/dev/null | tr -d '\r')"
  DEV_API="$("$SDK/platform-tools/adb" shell getprop ro.build.version.sdk 2>/dev/null | tr -d '\r')"
  echo "Device detected: model='$DEV_MODEL' build='$DEV_OS' api='$DEV_API' apk_sha256='$MAIN_SHA'"

  "$SDK/platform-tools/adb" install -r "$MAIN_APK"
  "$SDK/platform-tools/adb" install -r "$OUT_TEST_APK"

  set +e
  INSTR_OUT="$("$SDK/platform-tools/adb" shell am instrument -w -r dev.alessioc42.passcatcher.dev.test/dev.alessioc42.passcatcher.test.PassCatcherTestRunner 2>&1)"
  INSTR_RC=$?
  set -e
  echo "$INSTR_OUT" | grep -vE '^INSTRUMENTATION_RESULT: pc(qr|128)='

  if [ "$INSTR_RC" -ne 0 ]; then
    echo "ERROR: adb am instrument exited with status $INSTR_RC" >&2
    exit 1
  fi
  if echo "$INSTR_OUT" | grep -q "INSTRUMENTED TEST FAILED"; then
    echo "ERROR: Instrumented tests reported failure" >&2
    exit 1
  fi
  if ! echo "$INSTR_OUT" | grep -q "PASSCATCHER INSTRUMENTED TESTS PASSED"; then
    echo "ERROR: Missing expected PASSCATCHER INSTRUMENTED TESTS PASSED marker" >&2
    exit 1
  fi
  if ! echo "$INSTR_OUT" | grep -q "INSTRUMENTATION_CODE: -1"; then
    echo "ERROR: Instrumentation did not finish with RESULT_OK (INSTRUMENTATION_CODE: -1)" >&2
    exit 1
  fi
  printf '%s\n' "$INSTR_OUT" | python3 "$ROOT/scripts/verify_qr.py" --device
  if [ -n "${PC_DEVICE_REPORT:-}" ]; then
    kind=physical
    if [ "$("$SDK/platform-tools/adb" shell getprop ro.kernel.qemu | tr -d '\r')" = 1 ]; then kind=emulator; fi
    printf '%s %s\n' "$kind" "$DEV_API" > "$PC_DEVICE_REPORT"
  fi
  echo "Device instrumentation verified PASSED on $DEV_MODEL (API $DEV_API)."
else
  if [ "$REQUIRE_DEVICE" -eq 1 ]; then
    echo "ERROR: --require-device set, but no ADB device/emulator is attached." >&2
    exit 1
  fi
  echo "No ADB device/emulator attached; skipped live execution (use --require-device to fail when absent)."
fi
