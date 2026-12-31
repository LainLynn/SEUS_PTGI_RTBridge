#!/usr/bin/env bash
# Frame Warp's offline GPU check. Run ./build.sh first.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
PRISM="$HOME/.local/share/PrismLauncher"
L="$PRISM/libraries"; JDK="$PRISM/java/java-runtime-epsilon/bin"; V=3.4.3
OUT="$(mktemp -d)"; trap 'rm -rf "$OUT"' EXIT
CP="$ROOT/build/classes:$L/org/joml/joml/1.10.8/joml-1.10.8.jar:$L/org/slf4j/slf4j-api/2.0.17/slf4j-api-2.0.17.jar"
for m in lwjgl lwjgl-vulkan lwjgl-shaderc; do CP="$CP:$L/org/lwjgl/$m/$V/$m-$V.jar"; done
for j in $(find "$L"/org/lwjgl/lwjgl-natives-linux "$L"/org/lwjgl/lwjgl-shaderc-natives-linux -name "*$V*.jar"); do CP="$CP:$j"; done
"$JDK/javac" -proc:none -nowarn -cp "$CP" -d "$OUT" "$ROOT/native/test/WarpTest.java"
"$JDK/java" --enable-native-access=ALL-UNNAMED -cp "$OUT:$CP" dev.rtbridge.WarpTest "$ROOT/native/build/librtbridge.so"
