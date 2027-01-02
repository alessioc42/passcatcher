#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
OUT="$ROOT/build/test-classes"
FIX_DIR="$ROOT/src/test/resources/fixtures"

for cmd in java javac python3 sha256sum; do
  if ! command -v "$cmd" >/dev/null 2>&1; then
    echo "ERROR: required command '$cmd' not found on PATH" >&2
    exit 1
  fi
done
echo "Toolchain: $(javac -version 2>&1) | $(python3 --version 2>&1)"
export PYTHONPATH="$ROOT/build/test-python${PYTHONPATH:+:$PYTHONPATH}"
python3 -c "import cv2, numpy, zxingcpp; print(f'Preflight OK: OpenCV {cv2.__version__}, NumPy {numpy.__version__}')"

# Mandatory fixture integrity & generator reproducibility verification (TEST-05)
if [ ! -f "$FIX_DIR/SHA256SUMS" ]; then
  echo "ERROR: Mandatory fixture checksum manifest missing: $FIX_DIR/SHA256SUMS" >&2
  exit 1
fi
(cd "$FIX_DIR" && sha256sum -c SHA256SUMS >/dev/null)

TMP_FIX="$(mktemp -d)"
cleanup_fix() { rm -rf "$TMP_FIX"; }
trap cleanup_fix EXIT
python3 "$ROOT/scripts/generate_fixtures.py" --out-dir "$TMP_FIX" >/dev/null
for gen_file in "$TMP_FIX"/*; do
  base="$(basename "$gen_file")"
  [ "$base" = "SHA256SUMS" ] && continue
  expected_hash="$(awk -v f="$base" '$2 == f {print $1}' "$FIX_DIR/SHA256SUMS")"
  actual_hash="$(sha256sum "$gen_file" | awk '{print $1}')"
  if [ -z "$expected_hash" ] || [ "$expected_hash" != "$actual_hash" ]; then
    echo "ERROR: Regenerated fixture '$base' diverged from SHA256SUMS ($actual_hash != $expected_hash)" >&2
    exit 1
  fi
done
echo "Fixtures SHA256SUMS + clean-dir generator reproducibility verified OK"

rm -rf "$OUT"
mkdir -p "$OUT"
python3 -B "$ROOT/scripts/test_generate_hosts.py"
python3 "$ROOT/scripts/generate_hosts.py" --out "$OUT" --check-docs

javac --release 11 -Xlint:all -d "$OUT" \
  "$ROOT/src/main/java/dev/alessioc42/passcatcher/AppVersion.java" \
  "$ROOT/src/main/java/dev/alessioc42/passcatcher/PassExceptions.java" \
  "$ROOT/src/main/java/dev/alessioc42/passcatcher/MiniJson.java" \
  "$ROOT/src/main/java/dev/alessioc42/passcatcher/BarcodeSymbology.java" \
  "$ROOT/src/main/java/dev/alessioc42/passcatcher/BarcodeRefreshGuard.java" \
  "$ROOT/src/main/java/dev/alessioc42/passcatcher/TotpGenerator.java" \
  "$ROOT/src/main/java/dev/alessioc42/passcatcher/RotatingBarcodeSpec.java" \
  "$ROOT/src/main/java/dev/alessioc42/passcatcher/PassModel.java" \
  "$OUT/gen/dev/alessioc42/passcatcher/GeneratedHosts.java" \
  "$ROOT/src/main/java/dev/alessioc42/passcatcher/WalletUrlParser.java" \
  "$ROOT/src/main/java/dev/alessioc42/passcatcher/JwtPassParser.java" \
  "$ROOT/src/main/java/dev/alessioc42/passcatcher/PkPassParser.java" \
  "$ROOT/src/main/java/dev/alessioc42/passcatcher/PassFetcher.java" \
  "$ROOT/src/main/java/dev/alessioc42/passcatcher/StoreCipher.java" \
  "$ROOT/src/main/java/dev/alessioc42/passcatcher/PassStore.java" \
  "$ROOT/src/main/java/dev/alessioc42/passcatcher/TutuPassPackager.java" \
  "$ROOT/src/main/java/dev/alessioc42/passcatcher/PassImportService.java" \
  "$ROOT/src/main/java/dev/alessioc42/passcatcher/QrCodeEncoder.java" \
  "$ROOT/src/main/java/dev/alessioc42/passcatcher/Code128Encoder.java" \
  "$ROOT/src/main/java/dev/alessioc42/passcatcher/CompanionCrypto.java" \
  "$ROOT/src/main/java/dev/alessioc42/passcatcher/CompanionPairings.java" \
  "$ROOT/src/main/java/dev/alessioc42/passcatcher/CompanionProtocol.java" \
  "$ROOT/src/main/java/dev/alessioc42/passcatcher/CompanionHttpServer.java" \
  "$ROOT/src/main/java/dev/alessioc42/passcatcher/CompanionPreview.java" \
  "$ROOT/src/main/java/dev/alessioc42/passcatcher/CompanionNetworks.java" \
  "$ROOT/src/main/java/dev/alessioc42/passcatcher/CompanionReceiver.java" \
  "$ROOT/src/test/java/dev/alessioc42/passcatcher/CompanionTest.java" \
  "$ROOT/src/test/java/dev/alessioc42/passcatcher/PassCatcherTest.java"

java -Xmx128m -Dpasscatcher.fixtures="$FIX_DIR" \
  -Dpasscatcher.companionVectors="$ROOT/src/test/resources/companion/vectors.json" \
  -cp "$OUT" dev.alessioc42.passcatcher.PassCatcherTest
echo "=== Verifying QR (scale 2 & 6, UTF-8 + ISO-8859-1 ECI) & Code128 (ISO 15417 + mod-103) ==="
java -Xmx128m -Dpasscatcher.fixtures="$FIX_DIR" -cp "$OUT" dev.alessioc42.passcatcher.PassCatcherTest --dump-qr | python3 -O "$ROOT/scripts/verify_qr.py"
