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
    if ! "$CXX" -std=$std -Wall -Wextra -UNDEBUG -I"$here" -I"$here/.." -o "$out/$name" "$src" "${extra[@]}"; then
        echo "FAIL (compile): $name"; fail=$((fail+1)); continue
    fi
    if "$out/$name"; then echo "PASS: $name"; else echo "FAIL (run): $name"; fail=$((fail+1)); fi
done
echo "$n test(s), $fail failure(s), std=$std"
exit "$fail"
