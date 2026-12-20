#!/usr/bin/env bash
# Host test runner: compiles each *_test.cpp separately with Termux clang++ and runs it.
# Multi-TU tests: if `<name>.srcs` exists next to `<name>.cpp` (e.g. loader_test.srcs), each
# non-empty, non-# line is an extra source path (relative to this directory) compiled as a separate
# translation unit and linked into that test; -DVECTOR_HOST_TEST=1 is then passed for all of them.
set -u
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
base="${TMPDIR:-/data/data/com.termux/files/usr/tmp}"
mkdir -p "$base" || exit 2
out="$(mktemp -d "$base/vector-hosttest.XXXXXX")" || exit 2
trap 'rm -rf "$out"' EXIT
CXX="${CXX:-clang++}"
std=c++23
# protocol.cpp is a thin wrapper over the Rust codec; build its staticlib once for the host tests.
rust_dir="$here/../main/rust"
rust_out="$out/rust"
ndk_clang="${ANDROID_NDK_HOME:-$HOME/android-ndk-dl-extract/android-ndk-r31-beta1}/toolchains/llvm/prebuilt/linux-arm64/bin/clang"
[ -x "$ndk_clang" ] || ndk_clang="$HOME/android-sdk-vector/ndk/30.0.16248370/toolchains/llvm/prebuilt/linux-arm64/bin/clang"
cargo_offline=()
if ls "$HOME"/.cargo/registry/src/*/libc-* >/dev/null 2>&1; then cargo_offline=(--offline); fi
(cd "$rust_dir" && \
  CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$rust_dir/aarch64-clang" \
  CARGO_LINKER_CLANG="$ndk_clang" \
  cargo build --release --target-dir "$rust_out" "${cargo_offline[@]}") || { echo "FAIL (rust build)"; exit 2; }
rust_lib="$(find "$rust_out/release" -maxdepth 1 -name 'libvector_hyos_companion.a' | head -1)"
[ -n "$rust_lib" ] || { echo "FAIL (rust lib missing)"; exit 2; }
"${CC:-clang}" -c "$here/logstub.c" -o "$out/logstub.o" || { echo "FAIL (log stub)"; exit 2; }
echo 'int main(){}' > "$out/probe.cpp"
"$CXX" -std=$std "$out/probe.cpp" -o "$out/probe" 2>/dev/null || { std=c++20; echo "note: falling back to -std=c++20"; }
fail=0; n=0
for src in "$here"/*_test.cpp; do
    [ -e "$src" ] || continue
    name="$(basename "$src" .cpp)"
    n=$((n+1))
    extra=()
    if [ -f "$here/$name.srcs" ]; then
        extra+=(-DVECTOR_HOST_TEST=1)
        while IFS= read -r line || [ -n "$line" ]; do
            case "$line" in ''|'#'*) continue ;; esac
            extra+=("$here/$line")
        done < "$here/$name.srcs"
    fi
    rust_link=()
    if [ -f "$here/$name.rust" ]; then
        rust_link=("$out/logstub.o" -L"$(dirname "$rust_lib")" -lvector_hyos_companion -lpthread -ldl -lm)
    fi
    if ! "$CXX" -std=$std -Wall -Wextra -UNDEBUG -I"$here" -I"$here/.." -I"$here/../../../native/include" -o "$out/$name" "$src" "${extra[@]}" "${rust_link[@]}"; then
        echo "FAIL (compile): $name"; fail=$((fail+1)); continue
    fi
    if "$out/$name"; then echo "PASS: $name"; else echo "FAIL (run): $name"; fail=$((fail+1)); fi
done
echo "$n test(s), $fail failure(s), std=$std"
exit "$fail"
