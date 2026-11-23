Offline compile check for the patched pack (not Iris itself: includes resolved, small shims for SEUS's old GLSL).
  python3 flatten.py <pack shaders dir> deferred2.fsh out.frag RTBRIDGE_RT RTBRIDGE_HASH_CACHE MC_VERSION=12100 IS_IRIS
  java -cp .:<LWJGL core + shaderc jars and their linux natives> PackCheck out.frag
