package dev.rtbridge.mixin.iris;

import dev.rtbridge.HandMotion;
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
        uniforms.uniform4f(UniformUpdateFrequency.PER_FRAME, "rtbridgeLightning", dev.rtbridge.Lightning::uniform);
        // the shared wind (dev.rtbridge.Wind): now, and integrated over time (clouds)
        uniforms.uniform4f(UniformUpdateFrequency.PER_FRAME, "rtbridgeWind", dev.rtbridge.Wind::now);
        uniforms.uniform4f(UniformUpdateFrequency.PER_FRAME, "rtbridgeWindDrift", dev.rtbridge.Wind::drift);
    }
}
