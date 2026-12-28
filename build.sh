#!/usr/bin/env bash
set -euo pipefail

# Reproducible build locale & timestamp normalization
export LC_ALL=C
export TZ=UTC
SOURCE_DATE_EPOCH="${SOURCE_DATE_EPOCH:-1766400000}"

RELEASE_MODE=0
WORK_BASE_OVERRIDE=""
OUT_DIR_OVERRIDE=""
KEEP_CLASSES_DIR=""
while [ $# -gt 0 ]; do
  case "$1" in
    --release)
      RELEASE_MODE=1
      shift
      ;;
    --work-dir)
      WORK_BASE_OVERRIDE="${2:?--work-dir requires a path}"
      shift 2
      ;;
    --out-dir)
      OUT_DIR_OVERRIDE="${2:?--out-dir requires a path}"
      shift 2
      ;;
    --export-classes-dir)
      KEEP_CLASSES_DIR="${2:?--export-classes-dir requires a path}"
      shift 2
      ;;
    *)
      echo "ERROR: Unknown argument: $1" >&2
      exit 1
      ;;
  esac
done

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SDK="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-$HOME/Android/Sdk}}"
BUILD_TOOLS="$SDK/build-tools/36.1.0"
PLATFORM_JAR="$SDK/platforms/android-36/android.jar"
MANIFEST="$ROOT/src/main/AndroidManifest.xml"
APP_VERSION_JAVA="$ROOT/src/main/java/dev/alessioc42/passcatcher/AppVersion.java"

canonical_path() {
  python3 -c 'import os, sys; print(os.path.realpath(sys.argv[1]))' "$1"
}

is_inside_dir() {
  local target_canon root_canon
  target_canon="$(canonical_path "$1")"
  root_canon="$(canonical_path "$2")"
  [ "$target_canon" = "$root_canon" ] || [[ "$target_canon" == "$root_canon/"* ]]
}

validate_safe_work_base() {
  local base_canon root_canon home_canon out_canon
  base_canon="$(canonical_path "$1")"
  root_canon="$(canonical_path "$ROOT")"
  home_canon="$(canonical_path "$HOME")"
  out_canon="$(canonical_path "$2")"
  if [ "$base_canon" = "/" ] || [ "$base_canon" = "$home_canon" ] || [ "$base_canon" = "$root_canon" ]; then
    echo "ERROR: Refusing unsafe --work-dir path: $base_canon" >&2
    exit 1
  fi
  if is_inside_dir "$root_canon" "$base_canon"; then
    echo "ERROR: Refusing --work-dir that is an ancestor of repository root: $base_canon" >&2
    exit 1
  fi
  if [ "$base_canon" = "$out_canon" ] || is_inside_dir "$out_canon" "$base_canon"; then
    echo "ERROR: Refusing --work-dir overlapping output directory: $base_canon" >&2
    exit 1
  fi
}

extract_cert_sha256_from_keystore() {
  local ks="$1" alias="$2" pw="$3"
  keytool -list -v -keystore "$ks" -alias "$alias" -storepass:file "$pw" 2>/dev/null \
    | sed -n 's/^[[:space:]]*SHA256:[[:space:]]*\([0-9a-fA-F:]*\)[[:space:]]*$/\1/p' \
    | head -n 1 | tr -d ':' | tr 'A-F' 'a-f'
}

# Derive versionName & versionCode from AndroidManifest.xml (single source of truth)
VERSION_NAME="$(sed -n 's/.*android:versionName="\([^"]*\)".*/\1/p' "$MANIFEST" | head -n 1)"
VERSION_CODE="$(sed -n 's/.*android:versionCode="\([^"]*\)".*/\1/p' "$MANIFEST" | head -n 1)"
if [ -z "$VERSION_NAME" ] || [ -z "$VERSION_CODE" ]; then
  echo "ERROR: Could not extract versionName/versionCode from $MANIFEST" >&2
  exit 1
fi

if ! grep -q "NAME = \"$VERSION_NAME\";" "$APP_VERSION_JAVA"; then
  echo "ERROR: AppVersion.java NAME does not match AndroidManifest.xml ($VERSION_NAME)" >&2
  exit 1
fi
if ! grep -q "CODE = $VERSION_CODE;" "$APP_VERSION_JAVA"; then
  echo "ERROR: AppVersion.java CODE does not match AndroidManifest.xml ($VERSION_CODE)" >&2
  exit 1
fi

echo "Toolchain: javac=$(javac -version 2>&1) | aapt2=$("$BUILD_TOOLS/aapt2" version 2>&1 | head -n 1) | zip=$(zip -v 2>&1 | head -n 2 | tail -n 1) | SOURCE_DATE_EPOCH=$SOURCE_DATE_EPOCH"

if [ -n "$OUT_DIR_OVERRIDE" ]; then
  OUT_DIR="$OUT_DIR_OVERRIDE"
elif [ "$RELEASE_MODE" -eq 1 ]; then
  OUT_DIR="$ROOT/dist/release"
else
  OUT_DIR="$ROOT/dist/dev"
fi
mkdir -p "$OUT_DIR"

# Safe work directory: create a uniquely owned child dir and ONLY delete that child dir on EXIT
if [ -n "$WORK_BASE_OVERRIDE" ]; then
  validate_safe_work_base "$WORK_BASE_OVERRIDE" "$OUT_DIR"
  mkdir -p "$WORK_BASE_OVERRIDE"
  WORK="$(mktemp -d "$WORK_BASE_OVERRIDE/pc-work.XXXXXX")"
else
  mkdir -p "$ROOT/build"
  WORK="$(mktemp -d "$ROOT/build/pc-work.XXXXXX")"
fi
mkdir -p "$WORK/gen" "$WORK/classes" "$WORK/dex"

PASS_SPEC=""
cleanup() {
  if [ -n "$WORK" ] && [ -d "$WORK" ]; then
    rm -rf "$WORK"
  fi
}
trap cleanup EXIT

KEYSTORE_DIR="${PASSCATCHER_KEYSTORE_DIR:-${XDG_DATA_HOME:-$HOME/.local/share}/passcatcher-signing}"
DEV_DEFAULT_KEYSTORE="$KEYSTORE_DIR/passcatcher-dev-only.jks"
DEV_DEFAULT_PASS="$KEYSTORE_DIR/.dev-only-pass"
DEV_DEFAULT_ALIAS="${PASSCATCHER_DEV_KEY_ALIAS:-passcatcher-dev}"

if [ "$RELEASE_MODE" -eq 1 ]; then
  APP_ID="dev.alessioc42.passcatcher"
  if [ -d "$ROOT/keystore" ]; then
    echo "ERROR: Legacy in-repo keystore directory still exists at $ROOT/keystore; remove it before building a release." >&2
    exit 1
  fi
  KEYSTORE="${PASSCATCHER_KEYSTORE:?--release requires PASSCATCHER_KEYSTORE pointing outside the repo}"
  KEY_ALIAS="${PASSCATCHER_KEY_ALIAS:-passcatcher}"
  EXPECTED_CERT_RAW="${PASSCATCHER_EXPECTED_CERT_SHA256:?--release requires PASSCATCHER_EXPECTED_CERT_SHA256 (64-hex SHA-256 fingerprint)}"

  if [ ! -f "$KEYSTORE" ]; then
    echo "ERROR: Release keystore does not exist: $KEYSTORE" >&2
    exit 1
  fi
  if is_inside_dir "$KEYSTORE" "$ROOT"; then
    echo "ERROR: Release keystore MUST reside outside the repository checkout ($ROOT): $KEYSTORE" >&2
    exit 1
  fi
  if [ -n "${PASSCATCHER_PASS_FILE:-}" ]; then
    if [ ! -f "$PASSCATCHER_PASS_FILE" ]; then
      echo "ERROR: PASSCATCHER_PASS_FILE does not exist: $PASSCATCHER_PASS_FILE" >&2
      exit 1
    fi
    if is_inside_dir "$PASSCATCHER_PASS_FILE" "$ROOT"; then
      echo "ERROR: Release password file MUST reside outside the repository checkout ($ROOT)" >&2
      exit 1
    fi
    PW_PATH="$PASSCATCHER_PASS_FILE"
  elif [ -n "${PASSCATCHER_KEY_PASS:-}" ]; then
    PASS_SPEC="env:PASSCATCHER_KEY_PASS"
  else
    echo "ERROR: --release requires PASSCATCHER_PASS_FILE or PASSCATCHER_KEY_PASS" >&2
    exit 1
  fi
else
  # Strictly isolated development build: separate applicationId (dev.alessioc42.passcatcher.dev)
  # and dedicated dev-only signing key (NEVER reads PASSCATCHER_KEYSTORE release credentials!)
  APP_ID="dev.alessioc42.passcatcher.dev"
  mkdir -p "$KEYSTORE_DIR"
  chmod 700 "$KEYSTORE_DIR"
  KEYSTORE="${PASSCATCHER_DEV_KEYSTORE:-$DEV_DEFAULT_KEYSTORE}"
  PASS_FILE="${PASSCATCHER_DEV_PASS_FILE:-$DEV_DEFAULT_PASS}"
  KEY_ALIAS="$DEV_DEFAULT_ALIAS"
  EXPECTED_CERT_RAW="${PASSCATCHER_DEV_EXPECTED_CERT_SHA256:-}"

  if [ -d "$ROOT/keystore" ]; then
    echo "WARNING: Legacy credentials exist inside checkout at $ROOT/keystore — remove them!" >&2
  fi

  if [ -f "$PASS_FILE" ]; then
    PW_PATH="$PASS_FILE"
  else
    umask 077
    python3 -c 'import secrets; print(secrets.token_urlsafe(24), end="")' > "$PASS_FILE"
    chmod 600 "$PASS_FILE"
    PW_PATH="$PASS_FILE"
  fi

  if [ ! -f "$KEYSTORE" ]; then
    echo "Generating isolated dev-only keystore at $KEYSTORE..."
    keytool -genkeypair \
      -keystore "$KEYSTORE" \
      -storepass:file "$PW_PATH" \
      -keypass:file "$PW_PATH" \
      -alias "$KEY_ALIAS" \
      -keyalg RSA \
      -keysize 2048 \
      -validity 10000 \
      -dname "CN=PassCatcher Dev Only, O=LocalDev, C=DE" >/dev/null 2>&1
    chmod 600 "$KEYSTORE"
  fi
fi

echo "[1/6] Compiling resources with aapt2..."
"$BUILD_TOOLS/aapt2" compile --dir "$ROOT/src/main/res" -o "$WORK/res-compiled.zip"

echo "[2/6] Linking resources & generating R.java ($APP_ID v$VERSION_NAME / code $VERSION_CODE)..."
python3 "$ROOT/scripts/generate_hosts.py" --out "$WORK"
LINK_MANIFEST="$WORK/AndroidManifest.xml"
if [ "$APP_ID" != "dev.alessioc42.passcatcher" ]; then
  LINK_MANIFEST="$WORK/AndroidManifest.dev.xml"
  sed "s/dev[.]alessioc42[.]passcatcher[.]export/${APP_ID}.export/g" \
    "$WORK/AndroidManifest.xml" > "$LINK_MANIFEST"
fi
AAPT_LINK_ARGS=(
  -o "$WORK/base.unsigned.apk"
  -I "$PLATFORM_JAR"
  --manifest "$LINK_MANIFEST"
  --java "$WORK/gen"
  --auto-add-overlay
)
if [ "$APP_ID" != "dev.alessioc42.passcatcher" ]; then
  AAPT_LINK_ARGS+=(--rename-manifest-package "$APP_ID")
fi
"$BUILD_TOOLS/aapt2" link "${AAPT_LINK_ARGS[@]}" "$WORK/res-compiled.zip"

echo "[3/6] Compiling Java sources (release 11, low memory)..."
mapfile -d '' JAVA_SRCS < <(find "$ROOT/src/main/java" "$WORK/gen" -name '*.java' -print0 | sort -z)
javac --release 11 -Xlint:deprecation -classpath "$PLATFORM_JAR" -d "$WORK/classes" "${JAVA_SRCS[@]}"

if [ -n "$KEEP_CLASSES_DIR" ]; then
  if [ -e "$KEEP_CLASSES_DIR" ]; then
    echo "ERROR: class export directory already exists" >&2
    exit 1
  fi
  mkdir -p "$KEEP_CLASSES_DIR"
  cp -a "$WORK/classes/." "$KEEP_CLASSES_DIR/"
fi

echo "[4/6] Converting bytecode to DEX with d8..."
mapfile -d '' CLASS_FILES < <(find "$WORK/classes" -name '*.class' -print0 | sort -z)
JAVA_OPTS="-Xmx256m" "$BUILD_TOOLS/d8" \
  --release --min-api 31 \
  --lib "$PLATFORM_JAR" \
  --output "$WORK/dex" \
  "${CLASS_FILES[@]}"

echo "[5/6] Packaging & zipaligning APK (normalized timestamps)..."
cp "$WORK/base.unsigned.apk" "$WORK/unsigned.apk"
chmod 644 "$WORK/dex/classes.dex"
touch -d "@$SOURCE_DATE_EPOCH" "$WORK/dex/classes.dex"
(cd "$WORK/dex" && zip -q -X -j "$WORK/unsigned.apk" classes.dex)
"$BUILD_TOOLS/zipalign" -f -p 4 "$WORK/unsigned.apk" "$WORK/aligned.apk"

STAGED_APK="$WORK/staged.apk"
echo "[6/6] Signing & verifying APK (v2+v3)..."
"$BUILD_TOOLS/apksigner" sign \
  --ks "$KEYSTORE" \
  --ks-key-alias "$KEY_ALIAS" \
  --ks-pass "${PASS_SPEC:-file:$PW_PATH}" \
  --v1-signing-enabled false \
  --v2-signing-enabled true \
  --v3-signing-enabled true \
  --out "$STAGED_APK" \
  "$WORK/aligned.apk"

CERT_INFO="$("$BUILD_TOOLS/apksigner" verify --verbose --print-certs "$STAGED_APK")"
echo "$CERT_INFO"

ACTUAL_CERT_SHA256="$(echo "$CERT_INFO" \
  | sed -n 's/^Signer #1 certificate SHA-256 digest:[[:space:]]*\([0-9a-fA-F:]*\)[[:space:]]*$/\1/p' \
  | head -n 1 | tr -d ':' | tr 'A-F' 'a-f')"
if [[ ! "$ACTUAL_CERT_SHA256" =~ ^[0-9a-f]{64}$ ]]; then
  echo "ERROR: Could not extract valid 64-hex Signer #1 certificate SHA-256 digest" >&2
  exit 1
fi

# Enforce strict dev/release signing isolation!
if [ "$RELEASE_MODE" -eq 1 ]; then
  if [ -f "$DEV_DEFAULT_KEYSTORE" ] && [ -n "${PASSCATCHER_DEV_KEYSTORE:-}" ] && [ "$PASSCATCHER_DEV_KEYSTORE" != "$DEV_DEFAULT_KEYSTORE" ]; then
    DEFAULT_SHA="$(extract_cert_sha256_from_keystore "$DEV_DEFAULT_KEYSTORE" passcatcher-dev "$DEV_DEFAULT_PASS")"
    [[ "$DEFAULT_SHA" =~ ^[0-9a-f]{64}$ && "$DEFAULT_SHA" != "$ACTUAL_CERT_SHA256" ]] || { echo "Invalid or shared default dev certificate" >&2; exit 1; }
  fi
  if [ -f "${PASSCATCHER_DEV_KEYSTORE:-$DEV_DEFAULT_KEYSTORE}" ] || [ -n "${PASSCATCHER_DEV_KEYSTORE:-}" ]; then
    DEV_CERT_SHA256="$(extract_cert_sha256_from_keystore "${PASSCATCHER_DEV_KEYSTORE:-$DEV_DEFAULT_KEYSTORE}" "$DEV_DEFAULT_ALIAS" "${PASSCATCHER_DEV_PASS_FILE:-$DEV_DEFAULT_PASS}")"
    [[ "$DEV_CERT_SHA256" =~ ^[0-9a-f]{64}$ ]] || { echo "Invalid dev certificate" >&2; exit 1; }
    if [ "$ACTUAL_CERT_SHA256" = "$DEV_CERT_SHA256" ]; then
      echo "ERROR: Release signing certificate MUST NOT match development signing certificate ($ACTUAL_CERT_SHA256)!" >&2
      exit 1
    fi
  fi
else
  if [ -n "${PASSCATCHER_RELEASE_CERT_SHA256:-${PASSCATCHER_EXPECTED_CERT_SHA256:-}}" ]; then
    REL_NORM="$(printf '%s' "${PASSCATCHER_RELEASE_CERT_SHA256:-$PASSCATCHER_EXPECTED_CERT_SHA256}" | tr -d '[:space:]:' | tr 'A-F' 'a-f')"
    if [ "$ACTUAL_CERT_SHA256" = "$REL_NORM" ]; then
      echo "ERROR: Dev signing certificate MUST NOT match release certificate!" >&2
      exit 1
    fi
  fi
fi

if [ -n "$EXPECTED_CERT_RAW" ]; then
  EXPECTED_CERT_SHA256="$(printf '%s' "$EXPECTED_CERT_RAW" | tr -d '[:space:]:' | tr 'A-F' 'a-f')"
  if [[ ! "$EXPECTED_CERT_SHA256" =~ ^[0-9a-f]{64}$ ]]; then
    echo "ERROR: Expected certificate SHA-256 must be a complete 64-hex fingerprint" >&2
    exit 1
  fi
  if [ "$ACTUAL_CERT_SHA256" != "$EXPECTED_CERT_SHA256" ]; then
    echo "ERROR: Signer #1 SHA-256 ($ACTUAL_CERT_SHA256) != expected ($EXPECTED_CERT_SHA256)" >&2
    exit 1
  fi
  echo "Certificate SHA-256 exact match verified: $ACTUAL_CERT_SHA256"
fi

# Verify manifest badging before publishing
BADGING="$("$BUILD_TOOLS/aapt2" dump badging "$STAGED_APK")"
echo "$BADGING" | grep -q "name='$APP_ID'"
echo "$BADGING" | grep -q "versionCode='$VERSION_CODE'"
echo "$BADGING" | grep -q "versionName='$VERSION_NAME'"
echo "$BADGING" | grep -q "minSdkVersion:'31'"
echo "$BADGING" | grep -q "targetSdkVersion:'36'"

if [ "$RELEASE_MODE" -eq 1 ]; then
  OUT_APK="$OUT_DIR/PassCatcher-${VERSION_NAME}-release.apk"
else
  OUT_APK="$OUT_DIR/PassCatcher-${VERSION_NAME}-dev.apk"
fi
mv -f "$STAGED_APK" "$OUT_APK"
ls -lh "$OUT_APK"
sha256sum "$OUT_APK"
