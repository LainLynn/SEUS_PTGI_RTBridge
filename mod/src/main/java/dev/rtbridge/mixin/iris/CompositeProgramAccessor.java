package dev.rtbridge.mixin.iris;

import net.irisshaders.iris.pipeline.programs.CompositeProgram;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** The program's name ("deferred3", "composite6", ...) for the GPU pass timing. */
@Mixin(value = CompositeProgram.class, remap = false)
public interface CompositeProgramAccessor {
    @Accessor("name")
    String rtBridge$name();
}
