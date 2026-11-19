#!/usr/bin/env bash
# Downloads the third-party SDKs the native bridge builds against into third_party/. Nothing fetched here is committed.
# The NVIDIA DLSS SDK is licensed under the NVIDIA RTX SDKs License: by running this you accept it.
# FidelityFX SDK 1.1.4 (MIT) gets native/ffx/fidelityfx-1.1.4.patch (context size + 64-byte alignment fixes).
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
DLSS_TAG="v310.9.16"
FFX_TAG="v1.1.4"
mkdir -p "$ROOT/third_party"
cd "$ROOT/third_party"

sparse_clone() {  # url tag dir paths...
  local url="$1" tag="$2" dir="$3"; shift 3
  git -c advice.detachedHead=false clone --quiet --depth 1 --branch "$tag" --filter=blob:none --sparse "$url" "$dir"
  git -C "$dir" sparse-checkout set "$@"
}

if [ ! -d DLSS ]; then
  sparse_clone https://github.com/NVIDIA/DLSS.git "$DLSS_TAG" DLSS include lib/Linux_x86_64 lib/Windows_x86_64
fi
if [ ! -d FidelityFX-SDK-1.1.4 ]; then
  sparse_clone https://github.com/GPUOpen-LibrariesAndSDKs/FidelityFX-SDK.git "$FFX_TAG" FidelityFX-SDK-1.1.4 sdk
  git -C FidelityFX-SDK-1.1.4 apply "$ROOT/native/ffx/fidelityfx-1.1.4.patch"
fi
echo "SDKs ready in $ROOT/third_party"
