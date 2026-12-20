package com.anki.loomi.patcher;

import com.tencent.tinker.commons.dexpatcher.DexPatchApplier;
import org.jf.dexlib2.iface.ClassDef;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.jar.JarFile;
import java.util.zip.ZipFile;

import static java.nio.charset.StandardCharsets.UTF_8;

/** 只读离线验证。仅以原始基准和签名补丁为输入合成，拒绝复用历史输出。 */
public final class PatchAudit {
    private PatchAudit() {}

    /** @param args 基准目录、补丁路径、目标整包、Tinker ID、清单反射入口列表。 */
    public static void main(String[] args) throws Exception {
        var base = Path.of(args[0]);
        var original = base.resolve("app.apk");
        var registrars = new HashSet<String>();
        for (var name : args[4].split(",")) if (!name.isBlank()) registrars.add("L" + name.replace('.', '/') + ";");
        try (var old = new ZipFile(original.toFile())) {
            var originalTypes = readTypes(old);
            DexAudit.inspect(originalTypes, registrars);
            if (args[1].isEmpty()) return; // Only inspect the baseline.
            try (var patch = new JarFile(args[1], true)) {
                verifyEntries(patch, Files.readAllBytes(base.resolve("cert.der")), args[3]);
                originalTypes.keySet().removeIf(name -> !DexAudit.loader(name));
                // Continue independent read-only checks to diagnose both
                // malformed indexes and illegal references in one report.
                var problems = new ArrayList<String>();
                var seen = merge(old, patch, originalTypes, problems);
                try {
                    DexAudit.inspect(originalTypes, registrars);
                } catch (IllegalArgumentException error) {
                    problems.add(error.getMessage());
                }
                if (args[2].isEmpty()) problems.add("缺少目标整包");
                require(problems.isEmpty(), String.join("、", problems));
                var target = Path.of(args[2]);
                PatchGenerator.checkLibraries(original, target);
                try (var apk = new ZipFile(target.toFile())) {
                    coverage(seen, dexNames(old), dexNames(patch), dexNames(apk));
                    DexAudit.compare(readTypes(apk), originalTypes);
                }
            }
        }
    }

    /** 每个载荷条目都须由基准证书唯一签名。读取完条目才会触发 JAR 验签。 */
    private static void verifyEntries(JarFile patch, byte[] pin, String baseId) throws Exception {
        var names = new HashSet<String>();
        for (var entry : Collections.list(patch.entries())) {
            var name = entry.getName();
            require(names.add(name), "重复条目");
            if (entry.isDirectory() || name.startsWith("META-INF/")) continue;
            read(patch, name);
            var signers = entry.getCodeSigners();
            require(signers != null && signers.length == 1 && Arrays.equals(pin,
                    signers[0].getSignerCertPath().getCertificates().get(0).getEncoded()), "补丁签名错误");
        }
        var properties = new Properties();
        properties.load(new ByteArrayInputStream(read(patch, "assets/package_meta.txt")));
        require(!baseId.isBlank() && baseId.equals(properties.getProperty("TINKER_ID")) &&
                baseId.equals(properties.getProperty("NEW_TINKER_ID")), "补丁基准错误");
    }

    /** @return 已验证并合入内存的业务 DEX 名称。测试 DEX 单独匹配工具自带文件。 */
    private static Set<String> merge(ZipFile old, ZipFile patch, Map<String, ClassDef> types,
                                     List<String> problems) throws IOException {
        var seen = new HashSet<String>();
        for (var line : new String(read(patch, "assets/dex_meta.txt"), UTF_8).split("\\R")) {
            var fields = line.split(",", -1);
            require(fields.length == 8 && fields[1].isEmpty() && fields[7].equals("raw"), "不支持的 DEX 元数据");
            String name = fields[0];
            require(seen.add(name) && (name.matches("classes[0-9]*[.]dex") || name.equals("test.dex")), "DEX 名称无效");
            byte[] bytes = restore(old, patch, name, fields);
            require(md5(bytes).equals(fields[3]), "合成摘要错误 " + name);
            try {
                DexAudit.structure(bytes);
            } catch (IllegalArgumentException error) {
                problems.add(name + " " + error.getMessage());
            }
            if (name.equals("test.dex")) {
                try (var test = PatchAudit.class.getResourceAsStream("/test.dex")) {
                    require(test != null && Arrays.equals(bytes, test.readAllBytes()), "测试 DEX 不匹配");
                }
            } else {
                DexAudit.add(types, bytes, true);
            }
        }
        require(seen.remove("test.dex"), "缺少 Tinker 测试 DEX");
        require(seen.containsAll(dexNames(old)) && seen.containsAll(dexNames(patch)), "缺少 DEX 校验");
        return seen;
    }

    /** @return 新增、未变或由 Tinker 还原的 DEX 字节。 */
    private static byte[] restore(ZipFile old, ZipFile patch, String name, String[] fields) throws IOException {
        var source = old.getEntry(name);
        if (source == null) {
            require(fields[4].equals("0") && fields[5].equals("0"), "新增 DEX 元数据错误");
            return read(patch, name);
        }
        require(Long.toString(source.getCrc()).equals(fields[5]), "基准 CRC 错误");
        if (patch.getEntry(name) == null) {
            require(fields[4].equals("0"), "缺少差量");
            return read(old, name);
        }
        var delta = read(patch, name);
        require(md5(delta).equals(fields[4]), "差量摘要错误");
        var output = new ByteArrayOutputStream();
        try (var input = old.getInputStream(source)) {
            new DexPatchApplier(input, new ByteArrayInputStream(delta)).executeAndSaveTo(output);
        }
        return output.toByteArray();
    }

    /** 要求真实目标包和已核验业务 DEX 一一对应。 */
    static void coverage(Set<String> seen, Set<String> old, Set<String> patch, Set<String> target) {
        require(!seen.isEmpty() && seen.containsAll(old) && seen.containsAll(patch) && seen.equals(target),
                "DEX 集合不完整");
    }

    /** @return 全部原始 DEX 类索引。 */
    private static Map<String, ClassDef> readTypes(ZipFile apk) throws IOException {
        Map<String, ClassDef> types = new HashMap<>();
        for (String name : dexNames(apk)) {
            var bytes = read(apk, name);
            DexAudit.structure(bytes);
            DexAudit.add(types, bytes, false);
        }
        require(types.containsKey("Lcom/anki/loomi/Loomi;") && types.containsKey("Lcom/anki/loomi/update/PatchBoot;"),
                "缺少启动保护");
        return types;
    }

    /** @return 根目录中的全部业务 DEX。 */
    private static Set<String> dexNames(ZipFile zip) {
        var names = new HashSet<String>();
        for (var entry : Collections.list(zip.entries())) {
            String name = entry.getName();
            if (name.matches("classes[0-9]*[.]dex")) require(names.add(name), "重复 DEX");
        }
        return names;
    }

    /** @return 必须存在的条目内容。 */
    private static byte[] read(ZipFile zip, String name) throws IOException {
        var entry = zip.getEntry(name);
        require(entry != null, "缺失 " + name);
        try (var input = zip.getInputStream(entry)) { return input.readAllBytes(); }
    }

    /** @return Tinker 格式的内容校验值，身份认证独立使用签名证书。 */
    private static String md5(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(data));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
    }

    /** 任何未验证条件均阻止补丁通行。 */
    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalArgumentException(message + "，请改发整包");
    }
}
