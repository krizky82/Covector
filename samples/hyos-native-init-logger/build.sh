#!/data/data/com.termux/files/usr/bin/bash
# Builds libhyos_logger.so. With an NDK (CLANG=<ndk>/aarch64-linux-android34-clang) it builds the real
# arm64 module into out/lib/arm64-v8a/. Without one (Termux), it syntax-checks the source and builds a
# host .so with a stub <android/log.h>, then checks that only `native_init` is exported.
set -euo pipefail
cd "$(dirname "$0")"
OUT=out/lib/arm64-v8a
mkdir -p "$OUT"
if [ -n "${CLANG:-}" ]; then
  "$CLANG" -shared -fPIC -O2 -fvisibility=hidden -Wall -Wextra -Wl,-soname,libhyos_logger.so \
    -o "$OUT/libhyos_logger.so" libhyos_logger.c -llog
  SO="$OUT/libhyos_logger.so"
else
  STUB=$(mktemp -d "${TMPDIR:-/data/data/com.termux/files/usr/tmp}/hyoslog.XXXXXX")
  mkdir -p "$STUB/android"
  cat > "$STUB/android/log.h" <<'H'
#pragma once
enum { ANDROID_LOG_INFO = 4, ANDROID_LOG_WARN = 5, ANDROID_LOG_ERROR = 6 };
static inline int __android_log_print(int p, const char* t, const char* f, ...) { (void)p; (void)t; (void)f; return 0; }
H
  clang -fsyntax-only -Wall -Wextra -I"$STUB" libhyos_logger.c
  SO="$STUB/libhyos_logger.so"
  clang -shared -fPIC -O2 -fvisibility=hidden -Wall -Wextra -I"$STUB" -o "$SO" libhyos_logger.c
  echo "host build only (set CLANG=<ndk clang> for the arm64 module)"
fi
NAMES=$(llvm-nm -D --defined-only "$SO" | awk '{print $3}')
[ "$NAMES" = "native_init" ] || { echo "FAIL: unexpected exports: $NAMES"; exit 1; }
echo "OK: only native_init exported"
[ -z "${STUB:-}" ] || rm -rf "$STUB"
