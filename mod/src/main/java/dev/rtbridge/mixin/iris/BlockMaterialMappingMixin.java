package dev.rtbridge.mixin.iris;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.rtbridge.RTBridge;
import net.irisshaders.iris.IrisLogging;
import net.irisshaders.iris.shaderpack.materialmap.BlockMaterialMapping;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Set;
import java.util.TreeSet;

/**
 * Shader packs match block IDs through block tags with state properties (e.g. SEUS: "%minecraft:walls:north=low:...").
 * Mods put blocks into those vanilla tags that lack some of the properties (Macaw's pane windows in minecraft:walls,
 * curved gates in minecraft:fence_gates, ...). Iris then logs two warnings per tag entry, block and missing property:
 * ~100k lines per shader load. Iris's behaviour is unchanged (it ignores the property for that block); only the
 * warnings are collapsed into one summary line per load. Warnings for plain (non-tag) entries are left alone.
 */
@Mixin(value = BlockMaterialMapping.class, remap = false)
abstract class BlockMaterialMappingMixin {
    @Unique
    private static int rtBridge$suppressed;
    @Unique
    private static final Set<String> rtBridge$blocks = new TreeSet<>();

    @WrapOperation(method = "lambda$addTag$2", at = @At(value = "INVOKE", target = "Lnet/irisshaders/iris/IrisLogging;warn(Ljava/lang/String;)V"))
    private static void rtBridge$collapseTagWarning(IrisLogging logger, String message, Operation<Void> original) {
        rtBridge$suppressed++;
        // "- The block <id> has no property with the name <name>, ignoring!"
        int start = message.indexOf("The block ");
        int end = message.indexOf(" has no property");
        if (start >= 0 && end > start) rtBridge$blocks.add(message.substring(start + 10, end));
    }

    @Inject(method = "createBlockStateIdMap", at = @At("RETURN"))
    private static void rtBridge$summarizeTagWarnings(CallbackInfoReturnable<?> cir) {
        if (rtBridge$suppressed == 0) return;
        String examples = String.join(", ", rtBridge$blocks.stream().limit(5).toList());
        RTBridge.LOGGER.info("[RTBridge] Block ID map: {} modded blocks are in block tags the shader pack matches by state "
                        + "properties they don't have (e.g. {}); Iris ignores those properties for them. "
                        + "{} per-block warnings collapsed into this line.",
                rtBridge$blocks.size(), examples, rtBridge$suppressed / 2);
        rtBridge$suppressed = 0;
        rtBridge$blocks.clear();
    }
}
