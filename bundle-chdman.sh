#!/data/data/com.termux/files/usr/bin/env bash
# Taruh chdman + library Termux di lib/arm64-v8a supaya diekstrak Android
# ke nativeLibraryDir (direktori yang diizinkan exec untuk app).
set -euo pipefail

PREFIX="${PREFIX:-/data/data/com.termux/files/usr}"
SRC="${1:-$PREFIX/bin/chdman}"
DEST="lib/arm64-v8a"

if [ ! -f "$SRC" ]; then
  echo "ERROR: chdman tidak ditemukan: $SRC"
  exit 1
fi

mkdir -p "$DEST"
cp -f "$SRC" "$DEST/libchdman.so"
chmod 755 "$DEST/libchdman.so"

needs() {
  readelf -d "$1" 2>/dev/null | sed -n 's/.*(NEEDED).*\[\([^]]*\)\].*/\1/p'
}

seen=""
pending="$(needs "$SRC")"

while [ -n "$pending" ]; do
  next=""
  for lib in $pending; do
    case "$lib" in
      libc.so|libdl.so|libm.so|libpthread.so|librt.so|libutil.so|libandroid.so|libgcc_s.so.1)
        continue
        ;;
    esac
    case " $seen " in
      *" $lib "*) continue ;;
    esac
    seen="$seen $lib"

    candidate="$PREFIX/lib/$lib"
    if [ -f "$candidate" ]; then
      cp -f "$candidate" "$DEST/$lib"
      echo "bundled: $lib"
      next="$next $(needs "$candidate")"
    else
      echo "WARNING: library tidak ditemukan di prefix: $lib"
    fi
  done
  pending="$next"
done

# Shim FD: chdman membaca /fdsafe/0 dan /fdsafe/2 sebagai dup(fd).
# Dipasang sebagai DT_NEEDED supaya selalu ikut dimuat tanpa LD_PRELOAD.
SHIM_SRC="native/fdshim.c"
if [ ! -f "$SHIM_SRC" ]; then
  echo "ERROR: $SHIM_SRC tidak ditemukan"
  exit 1
fi
CC_BIN="${CC:-$(command -v clang || command -v gcc || true)}"
if [ -z "$CC_BIN" ]; then
  echo "ERROR: compiler C (clang/gcc) tidak ditemukan"
  exit 1
fi
"$CC_BIN" -shared -fPIC -O2 -o "$DEST/libfdshim.so" "$SHIM_SRC"
chmod 755 "$DEST/libfdshim.so"
echo "libfdshim.so: $(ls -lh "$DEST/libfdshim.so" | awk '{print $5}')"

if ! command -v patchelf >/dev/null 2>&1; then
  echo "ERROR: patchelf tidak ditemukan (dibutuhkan untuk memasang libfdshim)"
  exit 1
fi
if ! readelf -d "$DEST/libchdman.so" 2>/dev/null | grep -q 'libfdshim\.so'; then
  patchelf --add-needed libfdshim.so "$DEST/libchdman.so"
fi
# Cari libfdshim.so di folder yang sama, tidak bergantung LD_LIBRARY_PATH.
patchelf --set-rpath '$ORIGIN' "$DEST/libchdman.so"

echo "libchdman.so: $(ls -lh "$DEST/libchdman.so" | awk '{print $5}')"
echo "jumlah library: $(find "$DEST" -name '*.so' | wc -l)"
