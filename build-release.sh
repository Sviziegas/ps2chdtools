#!/data/data/com.termux/files/usr/bin/bash
set -euo pipefail

PROJECT_DIR="$(cd "$(dirname "$0")" && pwd)"
cd "$PROJECT_DIR"

# Personal release signing (NOT committed). Override via env if needed.
RELEASE_KEYSTORE="${RELEASE_KEYSTORE:-$PROJECT_DIR/.release/ps2chdtool-release.jks}"
RELEASE_KEYALIAS="${RELEASE_KEYALIAS:-ps2chdtool}"
RELEASE_STOREPASS_FILE="${RELEASE_STOREPASS_FILE:-$PROJECT_DIR/.release/storepass.txt}"

mkdir -p "$PROJECT_DIR/.release"
chmod 700 "$PROJECT_DIR/.release" 2>/dev/null || true

if [ ! -f "$RELEASE_KEYSTORE" ]; then
  if [ ! -f "$RELEASE_STOREPASS_FILE" ]; then
    tr -dc 'A-Za-z0-9' </dev/urandom | head -c 32 > "$RELEASE_STOREPASS_FILE"
    echo >> "$RELEASE_STOREPASS_FILE"
    chmod 600 "$RELEASE_STOREPASS_FILE" 2>/dev/null || true
  fi
  STOREPASS="$(tr -d '\r\n' < "$RELEASE_STOREPASS_FILE")"
  echo "Membuat keystore release pribadi: $RELEASE_KEYSTORE"
  keytool -genkeypair \
    -keystore "$RELEASE_KEYSTORE" \
    -storepass "$STOREPASS" \
    -keypass "$STOREPASS" \
    -alias "$RELEASE_KEYALIAS" \
    -keyalg RSA \
    -keysize 2048 \
    -validity 10000 \
    -dname "CN=PS2CHDTool, OU=Personal, O=Personal, L=Local, ST=Local, C=ID" >/dev/null
  chmod 600 "$RELEASE_KEYSTORE" 2>/dev/null || true
  echo "Keystore dibuat. Simpan folder .release/ (jangan di-commit)."
fi

if [ -z "${RELEASE_STOREPASS:-}" ]; then
  if [ ! -f "$RELEASE_STOREPASS_FILE" ]; then
    echo "ERROR: RELEASE_STOREPASS belum diset dan $RELEASE_STOREPASS_FILE tidak ada."
    exit 1
  fi
  RELEASE_STOREPASS="$(tr -d '\r\n' < "$RELEASE_STOREPASS_FILE")"
fi

export RELEASE_KEYSTORE
export RELEASE_STOREPASS
export RELEASE_KEYALIAS
export RELEASE_KEYPASS="${RELEASE_KEYPASS:-$RELEASE_STOREPASS}"
export OUT_APK="${OUT_APK:-$PROJECT_DIR/build/app-release.apk}"

echo "Build release pribadi..."
"$PROJECT_DIR/build.sh"

# Salin juga ke /sdcard/Download agar mudah dipasang
VER="$(grep -o 'android:versionName="[^"]*"' AndroidManifest.xml | head -1 | cut -d'"' -f2)"
DEST="/sdcard/Download/ps2chdtool-v${VER}-release.apk"
cp -f "$OUT_APK" "$DEST" 2>/dev/null && echo "Copied: $DEST" || echo "APK: $OUT_APK"
