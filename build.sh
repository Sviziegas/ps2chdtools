#!/data/data/com.termux/files/usr/bin/bash
set -euo pipefail

PROJECT_DIR="$(cd "$(dirname "$0")" && pwd)"
cd "$PROJECT_DIR"

PREFIX="${PREFIX:-/data/data/com.termux/files/usr}"
ANDROID_JAR="${ANDROID_JAR:-$PREFIX/share/java/android.jar}"
AAPT2_JAR="${AAPT2_JAR:-$PROJECT_DIR/android-sdk.jar}"

if [ ! -f "$ANDROID_JAR" ]; then
  echo "ERROR: android.jar untuk kompilasi belum ditemukan: $ANDROID_JAR"
  exit 1
fi

if [ ! -f "$AAPT2_JAR" ]; then
  echo "ERROR: android.jar untuk aapt2 belum ditemukan: $AAPT2_JAR"
  echo "Download dulu android.jar yang punya resources.arsc."
  exit 1
fi

rm -rf build
mkdir -p build/classes build/dex build/apk

# 1. Kompilasi Java -> .class
# ecj wrapper Termux sudah pakai -7 dan -cp android.jar secara default
ecj \
  -d build/classes \
  src/main/java/com/example/ps2chdtool/*.java

# 2. .class -> classes.dex
dx --dex --output=build/classes.dex build/classes

# 3. Manifest + resource + assets -> APK dasar
# assets harus didaftarkan lewat -A supaya AssetManager bisa membukanya.
AAPT_ASSETS=()
if [ -d assets ] && [ -n "$(ls -A assets 2>/dev/null)" ]; then
  AAPT_ASSETS+=(-A assets)
fi

aapt2 link \
  -o build/app-unsigned.apk \
  -I "$AAPT2_JAR" \
  --manifest AndroidManifest.xml \
  "${AAPT_ASSETS[@]}"

# 4. Masukkan classes.dex
(cd build && zip -q app-unsigned.apk classes.dex)

# 5. Masukkan native library (lib/<abi>/*.so), termasuk libchdman.so
if [ -d lib ] && [ -n "$(ls -A lib 2>/dev/null)" ]; then
  zip -qr build/app-unsigned.apk lib
fi

echo "Unsigned APK: build/app-unsigned.apk"

# 6. Pilih kunci signing.
# - Release : set RELEASE_KEYSTORE (dan RELEASE_STOREPASS/RELEASE_KEYPASS).
# - Debug   : fallback debug.keystore; JANGAN dipakai untuk distribusi.
if [ -n "${RELEASE_KEYSTORE:-}" ]; then
  if [ ! -f "$RELEASE_KEYSTORE" ]; then
    echo "ERROR: RELEASE_KEYSTORE tidak ditemukan: $RELEASE_KEYSTORE"
    exit 1
  fi
  if [ -z "${RELEASE_STOREPASS:-}" ]; then
    echo "ERROR: RELEASE_STOREPASS wajib diisi untuk build release."
    exit 1
  fi
  KEYSTORE="$RELEASE_KEYSTORE"
  STOREPASS="$RELEASE_STOREPASS"
  KEYPASS="${RELEASE_KEYPASS:-$RELEASE_STOREPASS}"
  KEYALIAS="${RELEASE_KEYALIAS:-release}"
  OUT_APK="${OUT_APK:-build/app-release.apk}"
  echo "Signing: RELEASE ($KEYSTORE, alias $KEYALIAS)"
else
  KEYSTORE="${KEYSTORE:-$PROJECT_DIR/debug.keystore}"
  STOREPASS="${STOREPASS:-android}"
  KEYPASS="${KEYPASS:-android}"
  KEYALIAS="${KEYALIAS:-androiddebugkey}"
  OUT_APK="${OUT_APK:-build/app-debug.apk}"
  echo "WARNING: memakai debug keystore. Hanya untuk pengujian, bukan distribusi."
  echo "         Untuk rilis: RELEASE_KEYSTORE=... RELEASE_STOREPASS=... ./build.sh"
fi

if [ ! -f "$KEYSTORE" ]; then
  if [ -n "${RELEASE_KEYSTORE:-}" ]; then
    echo "ERROR: keystore release tidak ditemukan."
    exit 1
  fi
  keytool -genkeypair \
    -keystore "$KEYSTORE" \
    -storepass "$STOREPASS" \
    -keypass "$KEYPASS" \
    -alias "$KEYALIAS" \
    -keyalg RSA \
    -keysize 2048 \
    -validity 10000 \
    -dname "CN=Debug, OU=Dev, O=Dev, L=Dev, ST=Dev, C=ID" >/dev/null 2>&1
fi

# 7. Tanda tangani APK (v2 + v3 otomatis oleh apksigner).
apksigner sign \
  --ks "$KEYSTORE" \
  --ks-key-alias "$KEYALIAS" \
  --ks-pass "pass:$STOREPASS" \
  --key-pass "pass:$KEYPASS" \
  --out "$OUT_APK" \
  build/app-unsigned.apk

apksigner verify --verbose "$OUT_APK"

echo "Signed APK: $OUT_APK"
