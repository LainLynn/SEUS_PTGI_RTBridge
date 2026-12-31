#!/usr/bin/env bash
# Builds the native DLSS bridge and the Fabric mod (no Gradle: MC 26.x is unobfuscated, so plain javac works).
#   ./build.sh            build only
#   ./build.sh install    build, then install mod, native lib and shader pack into the Prism instance
#   ./build.sh pack       only re-zip the patched shader pack (pack/seus-gfme-dlss) into the instance
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
PRISM="$HOME/.local/share/PrismLauncher"
INSTANCE="$PRISM/instances/Fabric 26.3/minecraft"
IRIS_JAR="$(ls "$INSTANCE"/mods/iris-fabric-*.jar | head -1)"
# Physics Mod (optional at runtime: its mixins are in a non-required config) is needed to compile them
PHYSICS_JAR="$(ls "$INSTANCE"/mods/physics-mod-*.jar 2>/dev/null | head -1)"
SODIUM_JAR="$(ls "$INSTANCE"/mods/sodium-fabric-*.jar | head -1)"  # compile-only: the Sodium settings page is optional
# Distant Horizons (optional at runtime: non-required mixin config) is needed to compile its mixins
DH_JAR="$(ls "$INSTANCE"/mods/DistantHorizons-*.jar 2>/dev/null | head -1)"
LIBS="$PRISM/libraries"
JDK="$PRISM/java/java-runtime-epsilon/bin"
SDK="$ROOT/third_party/DLSS"
OUT="$ROOT/build"
VERSION="$(sed -n 's/^ *"version": *"\([^"]*\)".*/\1/p' "$ROOT/mod/src/main/resources/fabric.mod.json" | head -1)"
[ -n "$VERSION" ] || { echo "no version in fabric.mod.json" >&2; exit 1; }

echo "== native"
cmake -S "$ROOT/native" -B "$ROOT/native/build" -DCMAKE_BUILD_TYPE=Release >/dev/null
cmake --build "$ROOT/native/build" --target rtbridge >/dev/null

echo "== java"
rm -rf "$OUT/classes" && mkdir -p "$OUT/classes" "$OUT/deps"
LOADER_JAR="$LIBS/net/fabricmc/fabric-loader/0.20.1/fabric-loader-0.20.1.jar"
if [ ! -f "$OUT/deps/mixinextras.jar" ]; then
  (cd "$OUT/deps" && unzip -o -q -j "$LOADER_JAR" 'META-INF/jars/mixinextras-fabric-*.jar' && mv mixinextras-fabric-*.jar mixinextras.jar)
fi
CP=$(printf '%s:' \
  "$LIBS/com/mojang/minecraft/26.3/minecraft-26.3-client.jar" \
  "$LOADER_JAR" \
  "$LIBS/net/fabricmc/sponge-mixin/0.17.5+mixin.0.8.7/sponge-mixin-0.17.5+mixin.0.8.7.jar" \
  "$OUT/deps/mixinextras.jar" \
  "$IRIS_JAR" \
  "$SODIUM_JAR" \
  "$PHYSICS_JAR" \
  "$DH_JAR" \
  "$LIBS/com/mojang/brigadier/1.3.10/brigadier-1.3.10.jar" \
  "$LIBS/org/joml/joml/1.10.8/joml-1.10.8.jar" \
  "$LIBS/org/jspecify/jspecify/1.0.0/jspecify-1.0.0.jar" \
  "$LIBS/com/mojang/datafixerupper/10.0.21/datafixerupper-10.0.21.jar" \
  "$LIBS/com/google/guava/guava/33.3.1-jre/guava-33.3.1-jre.jar" \
  "$LIBS/org/lwjgl/lwjgl/3.4.3/lwjgl-3.4.3.jar" \
  "$LIBS/org/lwjgl/lwjgl-vulkan/3.4.3/lwjgl-vulkan-3.4.3.jar" \
  "$LIBS/org/lwjgl/lwjgl-vma/3.4.3/lwjgl-vma-3.4.3.jar" \
  "$LIBS/org/lwjgl/lwjgl-sdl/3.4.3/lwjgl-sdl-3.4.3.jar" \
  "$LIBS/org/lwjgl/lwjgl-shaderc/3.4.3/lwjgl-shaderc-3.4.3.jar" \
  "$LIBS/org/slf4j/slf4j-api/2.0.17/slf4j-api-2.0.17.jar" \
  "$LIBS/it/unimi/dsi/fastutil/8.5.18/fastutil-8.5.18.jar")
"$JDK/javac" --release 25 -proc:none -Xlint:-options -cp "$CP" -d "$OUT/classes" \
  $(find "$ROOT/mod/src/main/java" -name '*.java')
cp -r "$ROOT/mod/src/main/resources/." "$OUT/classes/"
JAR="$OUT/rtbridge-$VERSION.jar"
rm -f "$JAR"
"$JDK/jar" --create --file "$JAR" -C "$OUT/classes" .
echo "built $JAR"

if [ "${1:-}" = "install" ]; then
  echo "== install -> $INSTANCE"
  mkdir -p "$INSTANCE/rtbridge/ngx"
  # Atomic replace (copy + rename): a running game keeps its already-open copies intact.
  atomic_install() { cp "$1" "$2.tmp" && mv -f "$2.tmp" "$2"; }
  for old in "$INSTANCE"/mods/rtbridge-*.jar; do
    [ -e "$old" ] && [ "$(basename "$old")" != "$(basename "$JAR")" ] && rm -f "$old"
  done
  atomic_install "$JAR" "$INSTANCE/mods/$(basename "$JAR")"
  atomic_install "$ROOT/native/build/librtbridge.so" "$INSTANCE/rtbridge/librtbridge.so"
  # Super Resolution, Ray Reconstruction and Frame Generation runtimes.
  cp -u "$SDK"/lib/Linux_x86_64/rel/libnvidia-ngx-dlss.so.* "$SDK"/lib/Linux_x86_64/rel/libnvidia-ngx-dlssd.so.* "$SDK"/lib/Linux_x86_64/rel/libnvidia-ngx-dlssg.so.* "$INSTANCE/rtbridge/ngx/"
  echo "installed"
fi

if [ "${1:-}" = "install" ] || [ "${1:-}" = "pack" ]; then
  echo "== shader pack"
  PACK_NAME="SEUS PTGI HRR Test 2.1 GFME 1.22 RC1 + RTBridge"
  PACK_ZIP="$INSTANCE/shaderpacks/$PACK_NAME.zip"
  (cd "$ROOT/pack/seus-gfme-dlss" && rm -f "$PACK_ZIP.new" && zip -qr -X "$PACK_ZIP.new" . && mv -f "$PACK_ZIP.new" "$PACK_ZIP")
  echo "packed $PACK_ZIP"
fi
