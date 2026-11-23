import java.nio.file.*;
import static org.lwjgl.util.shaderc.Shaderc.*;
public class PackCheck {
    public static void main(String[] a) throws Exception {
        for (String f : a) {
            String src = Files.readString(Path.of(f));
            long c = shaderc_compiler_initialize(), opt = shaderc_compile_options_initialize();
            shaderc_compile_options_set_target_env(opt, shaderc_target_env_opengl, shaderc_env_version_opengl_4_5);
            shaderc_compile_options_set_auto_bind_uniforms(opt, true);
            shaderc_compile_options_set_auto_map_locations(opt, true);
            long r = shaderc_compile_into_spv(c, org.lwjgl.system.MemoryUtil.memUTF8(src, false), shaderc_fragment_shader,
                org.lwjgl.system.MemoryUtil.memUTF8(f), org.lwjgl.system.MemoryUtil.memUTF8("main"), opt);
            boolean ok = shaderc_result_get_compilation_status(r) == shaderc_compilation_status_success;
            String msg = ok ? "" : shaderc_result_get_error_message(r);
            System.out.println(Path.of(f).getFileName() + ": " + (ok ? "OK" : "ERRORS\n" + String.join("\n", java.util.Arrays.stream(msg.split("\n")).limit(12).toList())));
        }
    }
}
