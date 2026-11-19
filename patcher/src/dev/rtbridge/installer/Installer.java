package dev.rtbridge.installer;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * Builds "SEUS PTGI HRR Test 2.1 GFME 1.22 RC1 + RTBridge" on the user's machine:
 * 1. checks the user's own SEUS PTGI HRR Test 2.1 zip (from Sonic Ether's Patreon),
 * 2. runs GeForceLegend's unedited GFME 1.22 patch jar on it,
 * 3. applies the RTBridge delta (our code only; everything else is copied from the user's GFME output),
 * 4. optionally downloads the NVIDIA DLSS runtime libraries from NVIDIA's DLSS repository.
 * The delta stores only our own text: nothing 12+ bytes long from SEUS/GFME (see tools/make_patch.py).
 */
public final class Installer {
    static final String SEUS_ZIP = "SEUS PTGI HRR Test 2.1.zip";
    static final String SEUS_MD5 = "a2f6feaf818e09dafd9a2afedcae5ba0";
    static final String GFME_JAR = "SEUS_PTGI_HRR_Test_2.1_GFME_v1.22.jar";
    static final String GFME_JAR_SHA256 = "f1dab475c030992797f1052a798368d3990481fd69b86616264f87116979f0ed";
    static final String GFME_OUT = "SEUS PTGI HRR Test 2.1 GFME 1.22 RC1.zip";
    static final String PACK_NAME = "SEUS PTGI HRR Test 2.1 GFME 1.22 RC1 + RTBridge.zip";

    static final String NGX_REPO = "https://raw.githubusercontent.com/NVIDIA/DLSS/v310.9.16/";

    /** Per-platform native bridge name and NVIDIA runtime files (DLSS SDK 310.9.16: SR, RR, FG). */
    record Platform(String id, String bridge, String ngxDir, String[][] ngx) {}

    static final Platform LINUX_X64 = new Platform("linux-x86_64", "librtbridge.so", "lib/Linux_x86_64/rel/",
        new String[][] {
            {"libnvidia-ngx-dlss.so.310.9.16", "30982c937afed85c96b8d313323de9a650a2eec6de1bb0f714b21750f4ce98f6"},
            {"libnvidia-ngx-dlssd.so.310.9.16", "a5d59de18841f15779039dda567a15dd723ba737915f489271fdb5f109fbfb96"},
            {"libnvidia-ngx-dlssg.so.310.9.16", "574839cae01c835de4d5845c36ca9cf75361f8160bd52397142c36a24e29e6f7"},
        });
    static final Platform WINDOWS_X64 = new Platform("windows-x86_64", "rtbridge.dll", "lib/Windows_x86_64/rel/",
        new String[][] {
            {"nvngx_dlss.dll", "d00b5b0ab29c3ca101b70c3a5ecb3a01b7ef33766a3383a28a18623083e6123e"},
            {"nvngx_dlssd.dll", "b49435ae346f227feafe7bbe937d88277ea0ee7323975ec06488f377fdb46cee"},
            {"nvngx_dlssg.dll", "8d59d49b36410dd6b62fef2503a5871d347415bd85d943fa0848563a95dd50c7"},
        });

    static Platform platform() throws Fail {
        String os = System.getProperty("os.name").toLowerCase(), arch = System.getProperty("os.arch").toLowerCase();
        boolean x64 = arch.equals("amd64") || arch.equals("x86_64");
        if (x64 && os.contains("linux")) return LINUX_X64;
        if (x64 && os.contains("win")) return WINDOWS_X64;
        throw new Fail("RTBridge supports x86-64 Linux and Windows only (this is " + os + " " + arch + ")");
    }

    public static void main(String[] args) {
        try {
            run(args);
        } catch (Fail f) {
            System.err.println("ERROR: " + f.getMessage());
            System.exit(1);
        } catch (Exception e) {
            e.printStackTrace();
            System.exit(1);
        }
    }

    static void usage() {
        System.out.println("""
            RTBridge installer for SEUS PTGI HRR Test 2.1 (+ GFME 1.22 by GeForceLegend)

            Usage: java -jar rtbridge-seus-installer.jar --minecraft <.minecraft dir> [options]
              --minecraft <dir>         instance folder containing mods/ and shaderpacks/: installs the mod,
                                        its native library, the shader pack and the NVIDIA DLSS libraries
              --seus <file>             your "SEUS PTGI HRR Test 2.1.zip" (default: next to this jar, then ~/Downloads)
              --out <dir>               write the pack here instead of <minecraft>/shaderpacks
                                        (with --out alone, only the shader pack is built)
              --skip-nvidia             do not download the NVIDIA DLSS runtime libraries
              --accept-nvidia-license   accept the NVIDIA RTX SDKs license without asking

            SEUS is (c) Cody Darr (Sonic Ether): get it from his Patreon. GFME is by GeForceLegend.
            """);
    }

    static void run(String[] args) throws Exception {
        Path minecraft = null, seus = null, out = null;
        boolean skipNvidia = false, acceptNvidia = false;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--minecraft" -> minecraft = Paths.get(arg(args, ++i));
                case "--seus" -> seus = Paths.get(arg(args, ++i));
                case "--out" -> out = Paths.get(arg(args, ++i));
                case "--skip-nvidia" -> skipNvidia = true;
                case "--accept-nvidia-license" -> acceptNvidia = true;
                case "-h", "--help" -> { usage(); return; }
                default -> throw new Fail("unknown option " + args[i] + " (see --help)");
            }
        }
        if (minecraft == null && out == null) { usage(); throw new Fail("pass --minecraft <dir> (or --out <dir>)"); }
        if (minecraft != null && !Files.isDirectory(minecraft)) throw new Fail("not a directory: " + minecraft);
        if (out == null) out = minecraft.resolve("shaderpacks");
        Platform platform = minecraft != null ? platform() : null;
        if (platform != null && Installer.class.getResource("/mod/" + platform.id() + "/" + platform.bridge()) == null)
            throw new Fail("this installer has no RTBridge build for " + platform.id() + " yet");

        printCredits();

        // 1. the user's own SEUS download
        if (seus == null) seus = findSeus();
        System.out.println("[1/5] Checking " + seus);
        if (!SEUS_MD5.equals(hex(digest("MD5", Files.readAllBytes(seus)))))
            throw new Fail("this is not the original \"" + SEUS_ZIP + "\" from Sonic Ether's Patreon (MD5 mismatch)");

        Path work = Files.createTempDirectory("rtbridge-seus");
        try {
            // 2. GeForceLegend's patch, run exactly as published
            System.out.println("[2/5] Running the GFME 1.22 patch by GeForceLegend");
            Path gfmeJar = work.resolve(GFME_JAR);
            try (InputStream in = resource("gfme/" + GFME_JAR)) {
                Files.copy(in, gfmeJar);
            }
            if (!GFME_JAR_SHA256.equals(hex(digest("SHA-256", Files.readAllBytes(gfmeJar)))))
                throw new Fail("bundled GFME jar is damaged");
            Files.copy(seus, work.resolve(SEUS_ZIP));
            Path java = Paths.get(System.getProperty("java.home"), "bin", isWindows() ? "java.exe" : "java");
            Process p = new ProcessBuilder(java.toString(), "-jar", gfmeJar.toString())
                .directory(work.toFile()).inheritIO().start();
            if (p.waitFor() != 0) throw new Fail("the GFME patch failed");
            Path gfmeZip = work.resolve(GFME_OUT);
            if (!Files.isRegularFile(gfmeZip)) throw new Fail("the GFME patch did not produce " + GFME_OUT);

            // 3. our delta
            System.out.println("[3/5] Applying the RTBridge changes");
            byte[] gfme = Files.readAllBytes(gfmeZip);
            Map<String, byte[]> pack;
            try (InputStream in = resource("rtbridge.delta")) {
                pack = Delta.apply(in.readAllBytes(), gfme, readZip(gfme));
            }
            Files.createDirectories(out);
            Path target = out.resolve(PACK_NAME);
            Path tmp = out.resolve(PACK_NAME + ".tmp");
            writeZip(tmp, pack);
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            System.out.println("      wrote " + target);
        } finally {
            deleteTree(work);
        }

        if (minecraft == null) {
            System.out.println("[4/5] [5/5] No --minecraft folder: mod and NVIDIA libraries not installed");
        } else {
            // 4. the mod jar + its native bridge
            installMod(minecraft, platform);
            // 5. NVIDIA runtime libraries
            if (skipNvidia) System.out.println("[5/5] Skipped NVIDIA DLSS libraries");
            else installNgx(minecraft.resolve("rtbridge").resolve("ngx"), platform, acceptNvidia);
        }
        System.out.println("Done. Select \"" + PACK_NAME.replace(".zip", "") + "\" in Iris' shader pack menu.");
    }

    static void printCredits() {
        System.out.println("""
            ------------------------------------------------------------------
             SEUS PTGI HRR Test 2.1  (c) Cody Darr / Sonic Ether - SEUS License
             GFME 1.22 patch          by GeForceLegend, included unedited
             RTBridge mod + changes  RTBridge project
             NVIDIA DLSS              (c) NVIDIA, NVIDIA RTX SDKs License
             This installer does not include SEUS. It modifies the copy       
             you downloaded from Sonic Ether's Patreon, on your computer only.
            ------------------------------------------------------------------""");
    }

    static void installMod(Path minecraft, Platform platform) throws Exception {
        System.out.println("[4/5] Installing the RTBridge mod (" + platform.id() + ")");
        String jarName;
        try (InputStream in = resource("mod/jar-name.txt")) {
            jarName = new String(in.readAllBytes(), StandardCharsets.UTF_8).trim();
        }
        Path mods = minecraft.resolve("mods");
        Files.createDirectories(mods);
        try (Stream<Path> s = Files.list(mods)) {
            for (Path old : s.toList()) {
                String n = old.getFileName().toString();
                if (n.startsWith("rtbridge-") && n.endsWith(".jar") && !n.equals(jarName)) {
                    Files.delete(old);
                    System.out.println("      removed old " + n);
                }
            }
        }
        installResource("mod/" + jarName, mods.resolve(jarName));
        Path base = minecraft.resolve("rtbridge");
        installResource("mod/" + platform.id() + "/" + platform.bridge(), base.resolve(platform.bridge()));
        for (String l : new String[] {"THIRD_PARTY_NOTICES.txt", "NVIDIA-RTX-SDK-LICENSE.txt"})
            installResource("licenses/" + l, base.resolve("licenses").resolve(l));
        System.out.println("      " + mods.resolve(jarName));
        System.out.println("      " + base.resolve(platform.bridge()));
    }

    /** Copy + atomic rename: a running game keeps its already-open copy. */
    static void installResource(String name, Path target) throws Exception {
        Files.createDirectories(target.getParent());
        Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
        try (InputStream in = resource(name)) {
            Files.copy(in, tmp, StandardCopyOption.REPLACE_EXISTING);
        }
        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    static void installNgx(Path dir, Platform platform, boolean accepted) throws Exception {
        System.out.println("[5/5] NVIDIA DLSS runtime libraries (DLSS SDK 310.9.16, from github.com/NVIDIA/DLSS)");
        System.out.println("      These are licensed by NVIDIA under the NVIDIA RTX SDKs License:");
        System.out.println("      https://github.com/NVIDIA/DLSS/blob/v310.9.16/LICENSE.txt");
        if (!accepted) {
            if (System.console() == null)
                throw new Fail("pass --accept-nvidia-license or --skip-nvidia when running without a terminal");
            String a = System.console().readLine("      Download them and accept that license? [y/N] ");
            if (a == null || !a.trim().toLowerCase().startsWith("y")) {
                System.out.println("      Skipped. DLSS will stay off until these files are in " + dir);
                return;
            }
        }
        Files.createDirectories(dir);
        HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(30)).build();
        for (String[] f : platform.ngx()) {
            Path target = dir.resolve(f[0]);
            if (Files.isRegularFile(target) && f[1].equals(hex(digest("SHA-256", Files.readAllBytes(target))))) {
                System.out.println("      " + f[0] + " already present");
                continue;
            }
            System.out.println("      downloading " + f[0]);
            HttpResponse<byte[]> r = http.send(
                HttpRequest.newBuilder(URI.create(NGX_REPO + platform.ngxDir() + f[0])).header("User-Agent", "rtbridge-installer").build(),
                HttpResponse.BodyHandlers.ofByteArray());
            if (r.statusCode() != 200) throw new Fail("download failed (HTTP " + r.statusCode() + "): " + f[0]);
            if (!f[1].equals(hex(digest("SHA-256", r.body())))) throw new Fail("checksum mismatch for " + f[0]);
            Path tmp = dir.resolve(f[0] + ".tmp");
            Files.write(tmp, r.body());
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        }
    }

    static Path findSeus() throws Fail {
        List<Path> places = new ArrayList<>();
        try {
            Path self = Paths.get(Installer.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            places.add(self.getParent().resolve(SEUS_ZIP));
        } catch (Exception ignored) {
        }
        places.add(Paths.get(System.getProperty("user.home"), "Downloads", SEUS_ZIP));
        places.add(Paths.get(SEUS_ZIP));
        for (Path p : places) if (Files.isRegularFile(p)) return p;
        throw new Fail("\"" + SEUS_ZIP + "\" not found; download it from Sonic Ether's Patreon and pass --seus <file>");
    }

    static Map<String, byte[]> readZip(byte[] zip) throws IOException {
        Map<String, byte[]> files = new LinkedHashMap<>();
        try (ZipInputStream z = new ZipInputStream(new java.io.ByteArrayInputStream(zip))) {
            for (ZipEntry e; (e = z.getNextEntry()) != null; )
                if (!e.isDirectory()) files.put(e.getName(), z.readAllBytes());
        }
        return files;
    }

    static void writeZip(Path file, Map<String, byte[]> files) throws IOException {
        try (OutputStream os = Files.newOutputStream(file); ZipOutputStream z = new ZipOutputStream(os)) {
            for (String name : files.keySet().stream().sorted().toList()) {
                ZipEntry e = new ZipEntry(name);
                e.setTime(0L);
                z.putNextEntry(e);
                z.write(files.get(name));
                z.closeEntry();
            }
        }
    }

    static InputStream resource(String name) throws Fail {
        InputStream in = Installer.class.getResourceAsStream("/" + name);
        if (in == null) throw new Fail("installer is missing " + name);
        return in;
    }

    static boolean isWindows() {
        return System.getProperty("os.name").toLowerCase().contains("win");
    }

    static String arg(String[] a, int i) throws Fail {
        if (i >= a.length) throw new Fail("missing value for " + a[i - 1]);
        return a[i];
    }

    static byte[] digest(String alg, byte[] data) throws Exception {
        return MessageDigest.getInstance(alg).digest(data);
    }

    static String hex(byte[] b) {
        return HexFormat.of().formatHex(b);
    }

    static void deleteTree(Path dir) {
        try (Stream<Path> s = Files.walk(dir)) {
            s.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
        } catch (IOException ignored) {
        }
    }

    static final class Fail extends Exception {
        Fail(String m) { super(m); }
    }

    /** Reader for the format written by tools/make_patch.py. */
    static final class Delta {
        static Map<String, byte[]> apply(byte[] delta, byte[] gfmeZip, Map<String, byte[]> gfme) throws Exception {
            DataInputStream in = new DataInputStream(new java.io.ByteArrayInputStream(delta));
            byte[] magic = in.readNBytes(8);
            if (!Arrays.equals(magic, "IDLSSD1\0".getBytes(StandardCharsets.US_ASCII))) throw new Fail("bad delta file");
            if (!Arrays.equals(in.readNBytes(32), digest("SHA-256", gfmeZip)))
                throw new Fail("GFME output is not the expected GFME 1.22 RC1 build");
            int nSrc = in.readInt();
            byte[][] src = new byte[nSrc][];
            for (int i = 0; i < nSrc; i++) {
                String name = in.readUTF();
                byte[] want = in.readNBytes(32);
                src[i] = gfme.get(name);
                if (src[i] == null || !Arrays.equals(want, digest("SHA-256", src[i])))
                    throw new Fail("GFME file missing or different: " + name);
            }
            int nOut = in.readInt();
            Map<String, byte[]> outFiles = new LinkedHashMap<>();
            for (int i = 0; i < nOut; i++) {
                String name = in.readUTF();
                byte[] want = in.readNBytes(32);
                int ops = in.readInt();
                ByteArrayOutputStream b = new ByteArrayOutputStream();
                for (int k = 0; k < ops; k++) {
                    int op = in.readUnsignedByte();
                    if (op == 1) {
                        int s = in.readInt(), off = in.readInt(), len = in.readInt();
                        b.write(src[s], off, len);
                    } else if (op == 2) {
                        b.write(in.readNBytes(in.readInt()));
                    } else {
                        throw new Fail("bad delta op " + op);
                    }
                }
                byte[] data = b.toByteArray();
                if (!Arrays.equals(want, digest("SHA-256", data))) throw new Fail("patch result differs for " + name);
                outFiles.put(name, data);
            }
            return outFiles;
        }
    }
}
