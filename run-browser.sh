#!/usr/bin/env bash
set -euo pipefail

# Builds the browser extension and opens it in a visible browser for trying it out, together with the test page of
# the website. The profile is separate from your own and kept in build/, so a paired phone stays paired. Set CHROME or FIREFOX to use another binary.
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
usage() {
  echo "Usage: $0 [chromium|firefox] [--fresh] [browser arguments or addresses...]"
  echo "  --fresh  starts with an empty profile"
}
ENGINE=chromium
FRESH=""
case "${1:-}" in
  chromium|firefox) ENGINE="$1"; shift ;;
  -h|--help) usage; exit ;;
  ""|-*|*:*) ;;
  *) usage >&2; exit 2 ;;
esac
if [ "${1:-}" = "--fresh" ]; then FRESH=1; shift; fi
for cmd in node python3; do
  command -v "$cmd" >/dev/null 2>&1 || { echo "ERROR: required command '$cmd' not found on PATH" >&2; exit 1; }
done

PROFILE="$ROOT/build/debug-browser/$ENGINE"
# A browser that is still open would mix the new files with the old texts and permissions it has already loaded.
if pgrep -f -- "$PROFILE" >/dev/null; then
  echo "Closing the $ENGINE window that is still open from last time..."
  pkill -f -- "run_browser.mjs $ENGINE .*$PROFILE" || true # Closes its browser as well.
  for ((i = 0; i < 100; i++)); do
    pgrep -f -- "$PROFILE" >/dev/null || break
    if [ "$i" = 50 ]; then pkill -f -- "$PROFILE" || true; fi
    sleep 0.1
  done
  if pgrep -f -- "$PROFILE" >/dev/null; then echo "ERROR: close the $ENGINE window first." >&2; exit 1; fi
fi
if [ -n "$FRESH" ]; then rm -rf "$PROFILE"; fi
mkdir -p "$PROFILE"
# Both browsers may be started at the same time. Chromium derives the ID, and with it the pairing, from the folder.
BUILD="$ROOT/build/extension"
if [ "$ENGINE" = firefox ]; then BUILD="$ROOT/build/debug-browser/firefox-extension"; fi
python3 "$ROOT/scripts/build_extension.py" --work-dir "$BUILD" --out-dir "$BUILD-zip" >/dev/null
if [ ! -d "$ROOT/website/node_modules/astro" ]; then
  echo "Installing the website's dependencies once..."
  (cd "$ROOT/website" && npm ci --no-audit --no-fund) || echo "WARNING: npm ci failed." >&2
fi
exec node "$ROOT/scripts/run_browser.mjs" "$ENGINE" "$BUILD/$ENGINE" "$PROFILE" "$@"
