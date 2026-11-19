#!/usr/bin/env bash
# Builds build/patcher/rtbridge-seus-installer.jar (shader pack delta + mod jar + native bridge per platform).
#   GFME_ZIP  GFME 1.22 RC1 output zip (the delta base)      default ~/Downloads/gfme/SEUS PTGI HRR Test 2.1 GFME 1.22 RC1.zip
#   GFME_JAR  GeForceLegend's unedited patch jar (bundled)   default ~/Downloads/gfme/SEUS_PTGI_HRR_Test_2.1_GFME_v1.22.jar
#   WINDOWS_BRIDGE  optional path to a rtbridge.dll to include for windows-x86_64
# Neither GFME file is kept in this repository.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(dirname "$HERE")"
GFME_ZIP="${GFME_ZIP:-$HOME/Downloads/gfme/SEUS PTGI HRR Test 2.1 GFME 1.22 RC1.zip}"
GFME_JAR="${GFME_JAR:-$HOME/Downloads/gfme/SEUS_PTGI_HRR_Test_2.1_GFME_v1.22.jar}"
JDK="${JDK:-$HOME/.local/share/PrismLauncher/java/java-runtime-epsilon/bin}"
OUT="$ROOT/build/patcher"

echo f1dab475c030992797f1052a798368d3990481fd69b86616264f87116979f0ed "$GFME_JAR" | sha256sum -c --quiet
echo 8e637e70fe70587b705aca28b0b5fff8d523c5c500186d4c76c5bad133d25976 "$GFME_ZIP" | sha256sum -c --quiet

echo "== mod + native bridge"
"$ROOT/build.sh" >/dev/null
MOD_JAR="$(ls -t "$ROOT"/build/rtbridge-*.jar | head -1)"

echo "== public pack + delta"
rm -rf "$OUT/classes" "$OUT/public-pack" && mkdir -p "$OUT/classes/gfme" "$OUT/classes/mod/linux-x86_64" "$OUT/classes/licenses"
python3 -I "$HERE/tools/public_pack.py" "$ROOT/pack/seus-gfme-dlss" "$OUT/public-pack"
python3 -I "$HERE/tools/make_patch.py" "$GFME_ZIP" "$OUT/public-pack" "$OUT/classes/rtbridge.delta" \
  --report "$OUT/literals.txt"

echo "== installer"
cp "$GFME_JAR" "$HERE/resources/gfme/README.txt" "$OUT/classes/gfme/"
cp "$MOD_JAR" "$OUT/classes/mod/" && basename "$MOD_JAR" > "$OUT/classes/mod/jar-name.txt"
cp "$ROOT/native/build/librtbridge.so" "$OUT/classes/mod/linux-x86_64/"
if [ -n "${WINDOWS_BRIDGE:-}" ]; then
  mkdir -p "$OUT/classes/mod/windows-x86_64" && cp "$WINDOWS_BRIDGE" "$OUT/classes/mod/windows-x86_64/rtbridge.dll"
fi
cp "$HERE/resources/licenses/THIRD_PARTY_NOTICES.txt" "$OUT/classes/licenses/"
cp "$ROOT/third_party/DLSS/LICENSE.txt" "$OUT/classes/licenses/NVIDIA-RTX-SDK-LICENSE.txt"
"$JDK/javac" --release 17 -d "$OUT/classes" $(find "$HERE/src" -name '*.java')
JAR="$OUT/rtbridge-seus-installer.jar"
rm -f "$JAR"
"$JDK/jar" --create --file "$JAR" --main-class dev.rtbridge.installer.Installer -C "$OUT/classes" .
echo "built $JAR ($(du -h "$JAR" | cut -f1); literal report: $OUT/literals.txt)"
