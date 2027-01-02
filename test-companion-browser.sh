#!/usr/bin/env bash
set -euo pipefail

# Browser companion tests in headless Chromium and Firefox: the built extension, the shipped Java receiver
# and a fake pass issuer. No Android needed. Browsers are found automatically or set with CHROME and FIREFOX.
# --allow-missing skips a browser that is not installed instead of failing.
# --emulator instead sends from both browsers to the installed development app on a running Android emulator.
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ALLOW_MISSING=""
EMULATOR=""
for arg in "$@"; do
  case "$arg" in
    --allow-missing) ALLOW_MISSING=1 ;;
    --emulator) EMULATOR=1 ;;
    *) echo "Usage: $0 [--allow-missing | --emulator]" >&2; exit 2 ;;
  esac
done
for cmd in java javac node python3 openssl; do
  command -v "$cmd" >/dev/null 2>&1 || { echo "ERROR: required command '$cmd' not found on PATH" >&2; exit 1; }
done

if [ -n "$EMULATOR" ]; then
  WORK="$ROOT/build/companion-browser-emulator"
  rm -rf "$WORK"
  python3 "$ROOT/scripts/build_extension.py" --work-dir "$WORK/extension" --out-dir "$WORK/dist"
  export ADB="${ADB:-${ANDROID_SDK_ROOT:-${ANDROID_HOME:-$HOME/Android/Sdk}}/platform-tools/adb}"
  PASSCATCHER_EXTENSION_BUILD="$WORK/extension" exec node --test "$ROOT/src/test/companion/browser-android.e2e.mjs"
fi

WORK="$ROOT/build/companion-browser"
CLASSES="$WORK/classes"
rm -rf "$WORK"
mkdir -p "$CLASSES"
python3 "$ROOT/scripts/generate_hosts.py" --out "$CLASSES"
SRC="$ROOT/src/main/java/dev/alessioc42/passcatcher"
TEST="$ROOT/src/test/java/dev/alessioc42/passcatcher"
javac --release 11 -Xlint:all -d "$CLASSES" \
  -sourcepath "$ROOT/src/main/java:$CLASSES/gen" \
  "$SRC/CompanionHttpServer.java" "$SRC/CompanionPairings.java" "$TEST/CompanionTest.java" "$TEST/CompanionHarness.java"
python3 "$ROOT/scripts/build_extension.py" --work-dir "$WORK/extension" --out-dir "$WORK/dist"

PASSCATCHER_TEST_CLASSES="$CLASSES" PASSCATCHER_EXTENSION_BUILD="$WORK/extension" \
  PASSCATCHER_ALLOW_MISSING="$ALLOW_MISSING" node --test "$ROOT/src/test/companion/browser.e2e.mjs"
echo "COMPANION BROWSER TESTS PASSED"
