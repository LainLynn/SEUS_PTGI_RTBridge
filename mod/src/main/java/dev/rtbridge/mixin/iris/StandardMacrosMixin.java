package dev.rtbridge.mixin.iris;

import com.google.common.collect.ImmutableList;
import dev.rtbridge.HashCache;
import dev.rtbridge.Hdr;
import dev.rtbridge.PhysicsModCompat;
import dev.rtbridge.RTBridge;
import dev.rtbridge.RayTracing;
import net.irisshaders.iris.gl.shader.StandardMacros;
import net.irisshaders.iris.helpers.StringPair;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Locale;

/**
 * Defines for the patched pack: RTBRIDGE_PHYSICS_MOD when Physics Mod is loaded (its water program only declares
 * Physics Mod's ocean blocks and textures then: Iris rejects samplers and uniform blocks nothing registers), RTBRIDGE_RT
 * while the mod's ray tracing is on (the pack's RT options read results only the mod writes).
 */
@Mixin(value = StandardMacros.class, remap = false)
abstract class StandardMacrosMixin {
    @Inject(method = "createStandardEnvironmentDefines", at = @At("RETURN"), cancellable = true, remap = false)
    private static void rtBridge$physicsModDefine(CallbackInfoReturnable<ImmutableList<StringPair>> cir) {
        ImmutableList.Builder<StringPair> defines = ImmutableList.<StringPair>builder().addAll(cir.getReturnValue());
        if (PhysicsModCompat.present()) defines.add(new StringPair("RTBRIDGE_PHYSICS_MOD", "1"));
        if (RayTracing.enabledForPack()) defines.add(new StringPair("RTBRIDGE_RT", "1"));
        // hash-grid light cache (HashCache; the pack's lib/HashCache.inc, bufferObject.7)
        if (HashCache.enabledForPack()) defines.add(new StringPair("RTBRIDGE_HASH_CACHE", "1"));
        // rtbridgeHandReprojection is registered (MatrixUniformsMixin): the hand's motion vectors (HandMotion)
        defines.add(new StringPair("RTBRIDGE_HAND_MOTION", "1"));
        // RTBridge draws lightning (thin branching bolts, lightning program: emitted light) and registers rtbridgeLightning
        defines.add(new StringPair("RTBRIDGE_LIGHTNING", "1"));
        // rtbridgeWind / rtbridgeWindDrift are registered: the shared wind (dev.rtbridge.Wind: clouds, rain)
        defines.add(new StringPair("RTBRIDGE_WIND", "1"));
        // rtbridgeSkyGlow is registered: light pollution from the world's lights (dev.rtbridge.SkyGlow; zero without RT)
        defines.add(new StringPair("RTBRIDGE_SKY_GLOW", "1"));
        // rtbridgeWeather is registered: precipitation at the camera, snow or rain (dev.rtbridge.Weather)
        defines.add(new StringPair("RTBRIDGE_WEATHER", "1"));
        // rtbridgeAurora is registered: polar lights in cold biomes on some nights (dev.rtbridge.Aurora)
        defines.add(new StringPair("RTBRIDGE_AURORA", "1"));
        // rtbridgeCloudBuildUp is registered: clouds gather before rain (dev.rtbridge.CloudBuildUp)
        defines.add(new StringPair("RTBRIDGE_CLOUD_BUILDUP", "1"));
        // rtbridgeNimbus is registered: the rain's cloud layer (dev.rtbridge.Nimbostratus)
        defines.add(new StringPair("RTBRIDGE_NIMBUS", "1"));
        // rtbridgeStorm / StormDir / StormMove / StormFlash are registered: the thunderstorm tower (dev.rtbridge.StormCell)
        defines.add(new StringPair("RTBRIDGE_STORM", "1"));
        float firefly = RTBridge.fireflyClamp();
        if (RayTracing.enabledForPack() && firefly > 0f)
            defines.add(new StringPair("RTBRIDGE_FIREFLY_CLAMP", String.format(Locale.ROOT, "%.3f", firefly)));
        if (Hdr.packHdr()) {
            defines.add(new StringPair("RTBRIDGE_HDR", "1"));
            defines.add(new StringPair("RTBRIDGE_HDR_RATIO", String.format(Locale.ROOT, "%.4f", Hdr.ratio())));
        }
        cir.setReturnValue(defines.build());
    }
}
