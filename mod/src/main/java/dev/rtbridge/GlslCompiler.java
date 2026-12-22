package dev.rtbridge;

import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;

import static org.lwjgl.util.shaderc.Shaderc.*;

/** Compiles the mod's compute shaders to SPIR-V (Vulkan 1.2, SPIR-V 1.5). */
final class GlslCompiler {
    private GlslCompiler() {
    }

    /**
     * @param file    name in the compiler's messages
     * @param what    what the shader is, for the exception when it does not compile
     * @param defines macro names and values, alternating
     * @return the SPIR-V; the caller frees it (memFree)
     */
    static ByteBuffer compute(String source, String file, String what, String... defines) {
        long compiler = shaderc_compiler_initialize();
        long options = shaderc_compile_options_initialize();
        // (source from the heap: the String overload copies it onto LWJGL's 64 KiB thread stack, too small for the GI's)
        ByteBuffer text = MemoryUtil.memUTF8(source, false), name = MemoryUtil.memUTF8(file), entry = MemoryUtil.memUTF8("main");
        long result = 0;
        try {
            shaderc_compile_options_set_target_env(options, shaderc_target_env_vulkan, shaderc_env_version_vulkan_1_2);
            shaderc_compile_options_set_target_spirv(options, shaderc_spirv_version_1_5);
            shaderc_compile_options_set_optimization_level(options, shaderc_optimization_level_performance);
            for (int i = 0; i + 1 < defines.length; i += 2) shaderc_compile_options_add_macro_definition(options, defines[i], defines[i + 1]);
            result = shaderc_compile_into_spv(compiler, text, shaderc_compute_shader, name, entry, options);
            if (shaderc_result_get_compilation_status(result) != shaderc_compilation_status_success)
                throw new IllegalStateException(what + ": " + shaderc_result_get_error_message(result));
            ByteBuffer bytes = shaderc_result_get_bytes(result);
            ByteBuffer copy = MemoryUtil.memAlloc(bytes.remaining());
            copy.put(bytes).flip();
            return copy;
        } finally {
            if (result != 0) shaderc_result_release(result);
            MemoryUtil.memFree(text);
            MemoryUtil.memFree(name);
            MemoryUtil.memFree(entry);
            shaderc_compile_options_release(options);
            shaderc_compiler_release(compiler);
        }
    }
}
