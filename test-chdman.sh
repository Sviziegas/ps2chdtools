#!/data/data/com.termux/files/usr/bin/env bash
# Uji cepat chdman hasil build: createcd + info + verifycd.
set -euo pipefail

CHDMAN="${1:-$PREFIX/bin/chdman}"
WORK="build/chdman-test"
mkdir -p "$WORK"

# 8 MiB data cukup untuk menguji jalur baca/tulis CHD.
if [ ! -f "$WORK/input.iso" ]; then
  dd if=/dev/urandom of="$WORK/input.iso" bs=1M count=8 status=none
fi

echo "== chdman version =="
"$CHDMAN" -version 2>&1 | head -5 || true

echo "== createcd =="
"$CHDMAN" createcd -i "$WORK/input.iso" -o "$WORK/output.chd" 2>&1 | tail -20

echo "== info =="
"$CHDMAN" info -i "$WORK/output.chd" 2>&1 | head -30

echo "== verify =="
"$CHDMAN" verify -i "$WORK/output.chd" 2>&1 | tail -20

ls -lh "$WORK/input.iso" "$WORK/output.chd"
