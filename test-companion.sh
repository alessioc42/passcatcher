#!/usr/bin/env bash
set -euo pipefail

# Browser companion tests that need Node but neither a browser nor Android:
# extension unit tests, and the shipped protocol.js against the shipped Java receiver.
# With --emulator it instead drives the installed development app on a running Android emulator.
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
if [ "${1:-}" = "--emulator" ]; then
  export ADB="${ADB:-${ANDROID_SDK_ROOT:-${ANDROID_HOME:-$HOME/Android/Sdk}}/platform-tools/adb}"
  exec node --test "$ROOT/src/test/companion/android.e2e.mjs"
fi
[ $# -eq 0 ] || { echo "Usage: $0 [--emulator]" >&2; exit 2; }
for cmd in java javac node python3 openssl; do
  command -v "$cmd" >/dev/null 2>&1 || { echo "ERROR: required command '$cmd' not found on PATH" >&2; exit 1; }
done

OUT="$ROOT/build/companion-classes"
rm -rf "$OUT"
mkdir -p "$OUT"
python3 "$ROOT/scripts/generate_hosts.py" --out "$OUT"
SRC="$ROOT/src/main/java/dev/alessioc42/passcatcher"
TEST="$ROOT/src/test/java/dev/alessioc42/passcatcher"
javac --release 11 -Xlint:all -d "$OUT" \
  -sourcepath "$ROOT/src/main/java:$OUT/gen" \
  "$SRC/CompanionHttpServer.java" "$SRC/CompanionPairings.java" "$TEST/CompanionTest.java" "$TEST/CompanionHarness.java" "$TEST/CodeDump.java"

cmp <(node "$ROOT/src/test/companion/generate_vectors.mjs") "$ROOT/src/test/resources/companion/vectors.json" \
  || { echo "ERROR: companion test vectors are out of date" >&2; exit 1; }

export PASSCATCHER_TEST_CLASSES="$OUT"
python3 "$ROOT/src/test/scripts/publish_extension_test.py"
node --test "$ROOT"/src/test/companion/*.test.mjs "$ROOT"/extension/tests/*.test.mjs
echo "COMPANION TESTS PASSED"
