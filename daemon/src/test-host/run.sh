#!/usr/bin/env bash
# Host tests for the daemon's Android-free HyperOS code: compiles the pure sources plus every
# *Test.kt here with kotlinc, then runs each test's main. Exits non-zero on any failure.
set -u
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
src="$here/../main/kotlin/org/matrix/vector/daemon"
# Pure (no android.*) sources under test. Keep this list in sync when adding pure files.
pure=(
  "$src/env/HyosProtocol.kt"
  "$src/env/HyosRuntimeStatus.kt"
  "$src/data/HyosSelection.kt"
  "$src/data/HyosDisabledMarkers.kt"
  "$src/data/HyosCache.kt"
  "$src/data/HyosHookPackages.kt"
  "$src/data/HyosZip.kt"
  "$src/data/HyosScopeSnapshot.kt"
)
base="${TMPDIR:-/data/data/com.termux/files/usr/tmp}"
mkdir -p "$base" || exit 2
out="$(mktemp -d "$base/vector-daemon-hosttest.XXXXXX")" || exit 2
trap 'rm -rf "$out"' EXIT

for f in "${pure[@]}"; do
  if grep -q '^import android\.' "$f" 2>/dev/null; then
    echo "FAIL: $f imports android.* and cannot be a host-tested pure source"; exit 1
  fi
done

tests=("$here"/*Test.kt)
if ! kotlinc -nowarn "${pure[@]}" "${tests[@]}" -d "$out/classes" 2>"$out/kotlinc.log"; then
  cat "$out/kotlinc.log"; echo "FAIL (compile)"; exit 1
fi

runner=kotlin; command -v kotlinr >/dev/null 2>&1 && runner=kotlinr
fail=0; n=0
for t in "${tests[@]}"; do
  cls="$(basename "$t" .kt)Kt"; n=$((n+1))
  if "$runner" -cp "$out/classes" "$cls"; then echo "PASS: $cls"; else echo "FAIL: $cls"; fail=$((fail+1)); fi
done
echo "$n test file(s), $fail failure(s)"
exit "$fail"
