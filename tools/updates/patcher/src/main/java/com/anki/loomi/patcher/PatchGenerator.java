package com.anki.loomi.patcher;

import com.tencent.tinker.build.patch.InputParam;
import com.tencent.tinker.build.patch.Runner;

import java.io.IOException;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.stream.Collectors;

/** 生成未签名的 Tinker 补丁，签名密钥由上层发布工具独立管理。 */
public final class PatchGenerator {
    private static final String PATCH = "patch_unsigned.apk";

    private static final List<String> LOADERS = List.of(
            "com.tencent.tinker.loader.*", "com.anki.loomi.Loomi", "com.anki.loomi.update.PatchBoot");

    private PatchGenerator() {}

    /** @param args 依次提供基线 APK、已应用稳定资源 ID 的新 APK 和全新输出目录的绝对路径。 */
    public static void main(String[] args) throws IOException {
        if (args.length != 3 || Arrays.stream(args).anyMatch(arg -> !Path.of(arg).isAbsolute())) {
            throw new IllegalArgumentException("请提供 oldApk、newApk 和 output 的绝对路径");
        }
        Path oldApk = apkPath(args[0]);
        Path newApk = apkPath(args[1]);
        checkLibraries(oldApk, newApk);
        boolean verified = matchingLoaders(System.getProperty("baseLoader", ""),
                System.getProperty("currentLoader", ""));
        Path output = newOutput(Path.of(args[2]));
        Path work = Files.createDirectory(output.resolve("work"));
        Runner.gradleRun(parameters(oldApk, newApk, work, verified));
        Path patch = work.resolve(PATCH);
        checkPatch(patch);
        Files.move(patch, output.resolve(PATCH));
    }

    /** @return 具有安全解压目录名的 APK 路径。Tinker 会截取首个 .apk 之前的名称。 */
    private static Path apkPath(String argument) {
        Path apk = Path.of(argument);
        String name = apk.getFileName() == null ? "" : apk.getFileName().toString();
        int end = name.indexOf(".apk");
        if (!name.endsWith(".apk") || end <= 0 || Set.of(".", "..").contains(name.substring(0, end))) {
            throw new IllegalArgumentException("请使用有效的 APK 文件名");
        }
        return apk;
    }

    /** @return 独占的新目录。Tinker 会递归清空其工作目录，禁止复用已有路径。 */
    static Path newOutput(Path output) throws IOException {
        return Files.createDirectory(output).toRealPath();
    }

    /** @return 只修补业务 DEX 和资源，排除加载补丁前就需要的启动类。 */
    private static InputParam parameters(Path oldApk, Path newApk, Path work, boolean verified) {
        return new InputParam.Builder()
                .setOldApk(oldApk.toString())
                .setNewApk(newApk.toString())
                .setOutBuilder(work.toString())
                .setUseSign(false)
                .setIgnoreWarning(false)
                .setDexMode("raw")
                .setDexFilePattern(new ArrayList<>(List.of("classes*.dex")))
                .setAllowLoaderInAnyDex(true)
                .setRemoveLoaderForAllDex(true)
                .setDexLoaderPattern(new ArrayList<>(LOADERS))
                // 原始启动类及依赖已核对时允许 R8 重新分配合成类名，所有加载类仍从补丁移除。
                .setDexIgnoreWarningLoaderPattern(verified ? new ArrayList<>(LOADERS) : new ArrayList<>())
                .setSoFilePattern(new ArrayList<>())
                .setResourceFilePattern(new ArrayList<>(List.of(
                        "res/*", "resources.arsc", "assets/*", "AndroidManifest.xml")))
                .setResourceIgnoreChangePattern(new ArrayList<>())
                .setResourceIgnoreChangeWarningPattern(new ArrayList<>())
                .setResourceLargeModSize(100)
                .setUseApplyResource(true)
                .setConfigFields(new HashMap<>())
                .create();
    }

    /** 仅在两份构建记录的原始加载组件完全相同时处理 R8 生成的调试和辅助类差异。 */
    static boolean matchingLoaders(String original, String current) {
        if (original.isEmpty() && current.isEmpty()) return false;
        if (!original.matches("[0-9a-f]{64}") || !original.equals(current)) {
            throw new IllegalArgumentException("加载器或启动保护变化，请发布完整 APK");
        }
        return true;
    }

    /** 比较库路径以及解压后的内容。应用未接管原生库的加载，任何变化都须发布完整 APK。 */
    static void checkLibraries(Path oldApk, Path newApk) throws IOException {
        try (var oldZip = FileSystems.newFileSystem(oldApk);
             var newZip = FileSystems.newFileSystem(newApk)) {
            Path oldManifest = oldZip.getPath("/AndroidManifest.xml");
            Path newManifest = newZip.getPath("/AndroidManifest.xml");
            if (Files.exists(oldManifest) != Files.exists(newManifest) ||
                    Files.exists(oldManifest) && Files.mismatch(oldManifest, newManifest) != -1) {
                throw new IllegalArgumentException("应用清单变化，请发布完整 APK");
            }
            Set<String> names = libraries(oldZip);
            if (!names.equals(libraries(newZip))) {
                throw new IllegalArgumentException("原生库列表变化，请发布完整 APK");
            }
            for (String name : names) {
                if (Files.mismatch(oldZip.getPath(name), newZip.getPath(name)) != -1) {
                    throw new IllegalArgumentException("原生库内容变化，请发布完整 APK");
                }
            }
        }
    }

    /** @return APK 中所有原生库的路径，涵盖各 ABI 及资源内附带的库。 */
    private static Set<String> libraries(FileSystem apk) throws IOException {
        try (var entries = Files.walk(apk.getPath("/"))) {
            return entries.map(Path::toString).filter(name -> name.endsWith(".so")).collect(Collectors.toSet());
        }
    }

    /** 只交付同一基线且有 DEX 或资源差异的补丁。 */
    static void checkPatch(Path patch) throws IOException {
        try (var zip = FileSystems.newFileSystem(patch)) {
            Properties meta = new Properties();
            try (var input = Files.newInputStream(zip.getPath("/assets/package_meta.txt"))) {
                meta.load(input);
            }
            String id = meta.getProperty("TINKER_ID", "");
            if (id.isBlank() || !id.equals(meta.getProperty("NEW_TINKER_ID"))) {
                throw new IllegalArgumentException("新旧 APK 的 TINKER_ID 必须相同且非空");
            }
            for (String name : List.of("/assets/dex_meta.txt", "/assets/res_meta.txt")) {
                Path entry = zip.getPath(name);
                if (Files.isRegularFile(entry) && Files.size(entry) > 0) return;
            }
            throw new IllegalArgumentException("未检测到可修补的 DEX 或资源差异");
        }
    }
}
