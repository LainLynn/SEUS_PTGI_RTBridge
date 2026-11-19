#!/usr/bin/env bash
# Compiles the FidelityFX SDK 1.1.4 frame interpolation + optical flow shaders (GLSL -> SPIR-V permutation headers)
# with AMD's prebuilt FidelityFX_SC.exe + glslangValidator.exe, run under Wine in an isolated, throwaway prefix.
# Mirrors the SDK's own CMake rules (CMakeCompileShaders.txt, CMakeShaders{Frameinterpolation,Opticalflow}.txt).
# Build-time only: nothing from Wine ships in the mod, only the generated headers in third_party/ffx-shaders/.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
SDK="$ROOT/third_party/FidelityFX-SDK-1.1.4/sdk"
OUT="$ROOT/third_party/ffx-shaders"
SC="$SDK/tools/binary_store/FidelityFX_SC.exe"
GPU="$SDK/include/FidelityFX/gpu"
SHADERS="$SDK/src/backends/vk/shaders"

export WINEPREFIX="$ROOT/third_party/.wine-ffx"   # separate prefix: your own ~/.wine is untouched
export WINEDEBUG=-all
mkdir -p "$OUT"

API=(-compiler=glslang -e CS --target-env vulkan1.2 -S comp -Os -DFFX_GLSL=1)

FI_ARGS=(
  -DFFX_FRAMEINTERPOLATION_OPTION_UPSAMPLE_SAMPLERS_USE_DATA_HALF=0
  -DFFX_FRAMEINTERPOLATION_OPTION_ACCUMULATE_SAMPLERS_USE_DATA_HALF=0
  -DFFX_FRAMEINTERPOLATION_OPTION_REPROJECT_SAMPLERS_USE_DATA_HALF=1
  -DFFX_FRAMEINTERPOLATION_OPTION_POSTPROCESSLOCKSTATUS_SAMPLERS_USE_DATA_HALF=0
  -DFFX_FRAMEINTERPOLATION_OPTION_UPSAMPLE_USE_LANCZOS_TYPE=2
  -reflection -DFFX_GPU=1
  "${API[@]}"
  "-DFFX_FRAMEINTERPOLATION_OPTION_LOW_RES_MOTION_VECTORS={0,1}"
  "-DFFX_FRAMEINTERPOLATION_OPTION_JITTER_MOTION_VECTORS={0,1}"
  "-DFFX_FRAMEINTERPOLATION_OPTION_INVERTED_DEPTH={0,1}"
  "-I$GPU" "-I$GPU/frameinterpolation")

OF_ARGS=(
  -reflection -DFFX_GPU=1
  "${API[@]}"
  "-DFFX_OPTICALFLOW_OPTION_HDR_COLOR_INPUT={0,1}"
  "-I$GPU" "-I$GPU/opticalflow")

compile() {  # <shader.glsl> <args...>
  local shader="$1"; shift
  local name; name="$(basename "$shader" .glsl)"
  # The four variants the SDK builds (wave32/wave64 x 32-bit/16-bit); for GLSL they differ only by name/FFX_HALF.
  for v in ":0" "_wave64:0" "_16bit:1" "_wave64_16bit:1"; do
    local suffix="${v%%:*}" half="${v##*:}"
    if [ -f "$OUT/${name}${suffix}_permutations.h" ]; then continue; fi
    echo "  ${name}${suffix}"
    wine "$SC" "$@" "-name=${name}${suffix}" "-DFFX_HALF=$half" "-output=$OUT" "$shader"
  done
}

echo "== frame interpolation"
for s in "$SHADERS"/frameinterpolation/*.glsl; do compile "$s" "${FI_ARGS[@]}"; done
echo "== optical flow"
for s in "$SHADERS"/opticalflow/*.glsl; do compile "$s" "${OF_ARGS[@]}"; done

echo "== done: $(ls "$OUT"/*_permutations.h | wc -l) permutation headers in $OUT"
