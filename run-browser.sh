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
if [ -n "$FRESH" ]; then rm -rf "$PROFILE"; fi
mkdir -p "$PROFILE"
python3 "$ROOT/scripts/build_extension.py" >/dev/null
if [ ! -d "$ROOT/website/node_modules/astro" ]; then
  echo "Installing the website's dependencies once..."
  (cd "$ROOT/website" && npm ci --no-audit --no-fund) || echo "WARNING: npm ci failed." >&2
fi
exec node "$ROOT/scripts/run_browser.mjs" "$ENGINE" "$ROOT/build/extension/$ENGINE" "$PROFILE" "$@"
