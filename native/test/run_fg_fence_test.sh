#!/usr/bin/env bash
# Offline Frame Generation picture check for DLSS and FSR (needs an RTX 40+ GPU for DLSS). Run ./build.sh first.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
OUT="$(mktemp -d)"; trap 'rm -rf "$OUT"' EXIT
VK="$(sed -n 's/^Vulkan_INCLUDE_DIR:[^=]*=//p' "$ROOT/native/build/CMakeCache.txt")"
gcc -O3 -march=native -fopenmp -w ${VK:+-I"$VK"} "$ROOT/native/test/fg_fence_test.c" -o "$OUT/fence" \
    "$ROOT/native/build/librtbridge.so" -Wl,-rpath,"$ROOT/native/build" -lvulkan -lm
mkdir "$OUT/app"
fail=0
for mode in DLSS FSR; do
    if [ "$mode" = FSR ]; then export FSR=1; else unset FSR; fi
    if ! "$OUT/fence" "$OUT/app" "$ROOT/third_party/DLSS/lib/Linux_x86_64/rel" > "$OUT/log" 2>&1; then fail=1; fi
    echo "$mode: $(grep -E '^(RESULT|ERR|fg fence test|generated fence)' "$OUT/log" | tr '\n' ' ')"
done
exit $fail
