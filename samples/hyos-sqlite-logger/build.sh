#!/data/data/com.termux/files/usr/bin/bash
# Builds out/lib/arm64-v8a/libvxh_module.so with Termux clang (aarch64 Android target).
set -euo pipefail
cd "$(dirname "$0")"
OUT=out/lib/arm64-v8a
mkdir -p "$OUT"
clang -shared -fPIC -O2 -fvisibility=hidden -Wall -Wextra \
  -Wl,-soname,libvxh_module.so -o "$OUT/libvxh_module.so" libvxh_module.c
echo "built $OUT/libvxh_module.so"
file "$OUT/libvxh_module.so" 2>/dev/null || true
echo "--- exported (llvm-nm -D --defined-only) ---"
SYMS=$(llvm-nm -D --defined-only "$OUT/libvxh_module.so")
echo "$SYMS"
NAMES=$(echo "$SYMS" | awk '{print $3}')
[ "$NAMES" = "vxh_module_init" ] || { echo "FAIL: unexpected exports"; exit 1; }
echo "OK: only vxh_module_init exported"
