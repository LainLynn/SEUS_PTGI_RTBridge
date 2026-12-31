package dev.rtbridge.mixin.iris;

import dev.rtbridge.Aurora;
import dev.rtbridge.CloudBuildUp;
import dev.rtbridge.HandMotion;
import dev.rtbridge.Lightning;
import dev.rtbridge.Nimbostratus;
import dev.rtbridge.SkyGlow;
import dev.rtbridge.StormCell;
import dev.rtbridge.Weather;
import dev.rtbridge.Wind;
import net.irisshaders.iris.gl.uniform.UniformHolder;
import net.irisshaders.iris.gl.uniform.UniformUpdateFrequency;
import net.irisshaders.iris.shaderpack.properties.PackDirectives;
import net.irisshaders.iris.uniforms.MatrixUniforms;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** rtbridgeHandReprojection for the pack: motion vectors of the first-person hand ({@link HandMotion}); rtbridgeLightning; rtbridgeWind, rtbridgeWindDrift. */
@Mixin(value = MatrixUniforms.class, remap = false)
abstract class MatrixUniformsMixin {
    @Inject(method = "addMatrixUniforms", at = @At("TAIL"), remap = false)
    private static void rtBridge$handReprojection(UniformHolder uniforms, PackDirectives directives, CallbackInfo ci) {
        uniforms.uniformMatrix(UniformUpdateFrequency.PER_FRAME, "rtbridgeHandReprojection", HandMotion::reprojection);
        // the nearest lightning bolt: xyz relative to the camera, w = its flash brightness (dev.rtbridge.Lightning)
        uniforms.uniform4f(UniformUpdateFrequency.PER_FRAME, "rtbridgeLightning", Lightning::uniform);
        // the shared wind (dev.rtbridge.Wind): now, and integrated over time (clouds)
        uniforms.uniform4f(UniformUpdateFrequency.PER_FRAME, "rtbridgeWind", Wind::now);
        uniforms.uniform4f(UniformUpdateFrequency.PER_FRAME, "rtbridgeWindDrift", Wind::drift);
        // light pollution from the world's lights (dev.rtbridge.SkyGlow): horizon dome direction xy, dome, zenith glow
        uniforms.uniform4f(UniformUpdateFrequency.PER_FRAME, "rtbridgeSkyGlow", SkyGlow::uniform);
        // precipitation at the camera for the pack's snow / rain fog (dev.rtbridge.Weather): amount, snow, thunder, 1
        uniforms.uniform4f(UniformUpdateFrequency.PER_FRAME, "rtbridgeWeather", Weather::uniform);
        // polar lights (dev.rtbridge.Aurora): visibility, activity, time (s), the night's pattern seed
        uniforms.uniform4f(UniformUpdateFrequency.PER_FRAME, "rtbridgeAurora", Aurora::uniform);
        // clouds gathering before rain (dev.rtbridge.CloudBuildUp): 0 fair .. 1 about to rain
        uniforms.uniform1f(UniformUpdateFrequency.PER_FRAME, "rtbridgeCloudBuildUp", CloudBuildUp::uniform);
        // the rain's cloud layer (dev.rtbridge.Nimbostratus): 0 none .. 1 closed
        uniforms.uniform1f(UniformUpdateFrequency.PER_FRAME, "rtbridgeNimbus", Nimbostratus::uniform);
        // the thunderstorm's cumulonimbus (dev.rtbridge.StormCell)
        uniforms.uniform4f(UniformUpdateFrequency.PER_FRAME, "rtbridgeStorm", StormCell::storm);
        uniforms.uniform4f(UniformUpdateFrequency.PER_FRAME, "rtbridgeStormDir", StormCell::direction);
        uniforms.uniform4f(UniformUpdateFrequency.PER_FRAME, "rtbridgeStormMove", StormCell::movement);
        uniforms.uniform4f(UniformUpdateFrequency.PER_FRAME, "rtbridgeStormFlash", StormCell::flash);
    }
}
