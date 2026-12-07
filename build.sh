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
mkdir -p build/classes build/dex build/apk build/gen

# Versi dibaca dari manifest supaya hanya ada satu sumber kebenaran.
VERSION_CODE="$(sed -n 's/.*android:versionCode="\([0-9][0-9]*\)".*/\1/p' AndroidManifest.xml | head -n 1)"
VERSION_NAME="$(sed -n 's/.*android:versionName="\([^"]*\)".*/\1/p' AndroidManifest.xml | head -n 1)"
echo "Versi: ${VERSION_NAME:-?} (kode ${VERSION_CODE:-?})"

# 1. Kompilasi resource bila ada folder res/.
#    R.java dihasilkan oleh aapt2 dan ikut dikompilasi bersama source Java.
AAPT_RES_INPUT=()
AAPT_JAVA_ARGS=()
if [ -d res ] && [ -n "$(ls -A res 2>/dev/null)" ]; then
  echo "Mengompilasi resource..."
  aapt2 compile --dir res -o build/res.zip
  AAPT_RES_INPUT+=(build/res.zip)
  AAPT_JAVA_ARGS+=(--java build/gen)
fi

# 2. Manifest + resource + assets -> APK dasar.
#    Assets harus didaftarkan lewat -A supaya AssetManager bisa membukanya.
AAPT_ASSETS=()
if [ -d assets ] && [ -n "$(ls -A assets 2>/dev/null)" ]; then
  AAPT_ASSETS+=(-A assets)
fi

AAPT_VERSION_ARGS=()
if [ -n "$VERSION_CODE" ]; then
  AAPT_VERSION_ARGS+=(--version-code "$VERSION_CODE")
fi
if [ -n "$VERSION_NAME" ]; then
  AAPT_VERSION_ARGS+=(--version-name "$VERSION_NAME")
fi

aapt2 link \
  -o build/app-unsigned.apk \
  -I "$AAPT2_JAR" \
  --manifest AndroidManifest.xml \
  "${AAPT_VERSION_ARGS[@]}" \
  "${AAPT_JAVA_ARGS[@]}" \
  "${AAPT_ASSETS[@]}" \
  "${AAPT_RES_INPUT[@]}"

# 3. Kompilasi Java -> .class (termasuk R.java bila ada resource).
JAVA_FILES=()
while IFS= read -r f; do
  JAVA_FILES+=("$f")
done < <(find src/main/java build/gen -name '*.java' 2>/dev/null)

# ecj wrapper Termux sudah pakai -7 dan -cp android.jar secara default
ecj -d build/classes "${JAVA_FILES[@]}"

# 4. .class -> classes.dex. Pakai d8 bila tersedia (lebih baru dari dx),
#    dengan fallback dx agar build lama tetap jalan.
if command -v d8 >/dev/null 2>&1; then
  echo "Dexing dengan d8..."
  CLASS_FILES=()
  while IFS= read -r f; do
    CLASS_FILES+=("$f")
  done < <(find build/classes -name '*.class')
  d8 --lib "$ANDROID_JAR" --min-api 24 --output build/dex "${CLASS_FILES[@]}"
  cp build/dex/classes.dex build/classes.dex
else
  echo "d8 tidak ditemukan, memakai dx..."
  dx --dex --output=build/classes.dex build/classes
fi

# 5. Masukkan classes.dex
(cd build && zip -q app-unsigned.apk classes.dex)

# 6. Masukkan native library (lib/<abi>/*.so), termasuk libchdman.so
if [ -d lib ] && [ -n "$(ls -A lib 2>/dev/null)" ]; then
  zip -qr build/app-unsigned.apk lib
fi

echo "Unsigned APK: build/app-unsigned.apk"

# 7. Pilih kunci signing.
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

# 8. Sejajarkan APK bila zipalign tersedia, lalu tanda tangani (v2 + v3).
APK_TO_SIGN=build/app-unsigned.apk
if command -v zipalign >/dev/null 2>&1; then
  echo "Menjalankan zipalign..."
  zipalign -f 4 build/app-unsigned.apk build/app-aligned.apk
  APK_TO_SIGN=build/app-aligned.apk
else
  echo "zipalign tidak ditemukan, melewati alignment."
fi

apksigner sign \
  --ks "$KEYSTORE" \
  --ks-key-alias "$KEYALIAS" \
  --ks-pass "pass:$STOREPASS" \
  --key-pass "pass:$KEYPASS" \
  --out "$OUT_APK" \
  "$APK_TO_SIGN"

apksigner verify --verbose "$OUT_APK"

echo "Signed APK: $OUT_APK"
