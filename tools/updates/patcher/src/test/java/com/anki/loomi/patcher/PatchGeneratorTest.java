package com.anki.loomi.patcher;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

/** 覆盖补丁生成器在调用 Tinker 前后的安全约束。 */
public class PatchGeneratorTest {
    /** 每条用例独享的 APK 目录。 */
    @Rule public final TemporaryFolder folder = new TemporaryFolder();

    /** 输出目录已存在时必须保留其中的内容。 */
    @Test public void neverReuseOutputDirectory() throws IOException {
        Path output = folder.newFolder().toPath();
        Path marker = Files.writeString(output.resolve("keep"), "data");
        assertThrows(FileAlreadyExistsException.class, () -> PatchGenerator.newOutput(output));
        assertEquals("data", Files.readString(marker));
    }

    /** Tinker 把第一个 .apk 之前的文件名当成待清空的目录名。 */
    @Test public void rejectUnsafeArchiveNames() throws IOException {
        Path dir = folder.newFolder().toPath();
        for (String name : new String[] {".apk", "..apk", "...apk", "app.zip"}) {
            String[] args = {dir.resolve(name).toString(), dir.resolve("new.apk").toString(),
                    dir.resolve("out").toString()};
            assertThrows(IllegalArgumentException.class, () -> PatchGenerator.main(args));
        }
    }

    /** 组件权限、导出属性等变化不可由 Tinker 安全处理。 */
    @Test public void forbidManifestChanges() throws IOException {
        Path old = archive(Map.of("AndroidManifest.xml", "old"));
        Path changed = archive(Map.of("AndroidManifest.xml", "new"));
        assertThrows(IllegalArgumentException.class, () -> PatchGenerator.checkLibraries(old, changed));
    }

    /** 从未记录摘要时使用 Tinker 的完整校验，签名工具不接受缺失或不一致的摘要。 */
    @Test public void loaderVerificationRequiresBothDigests() {
        String base = "a".repeat(64);
        assertEquals(false, PatchGenerator.matchingLoaders("", ""));
        assertEquals(true, PatchGenerator.matchingLoaders(base, base));
        assertThrows(IllegalArgumentException.class, () -> PatchGenerator.matchingLoaders(base, ""));
        assertThrows(IllegalArgumentException.class, () -> PatchGenerator.matchingLoaders(base, "b".repeat(64)));
    }

    /** 比较原生库内容和路径，对其他资源的变化放行。 */
    @Test public void forbidNativeLibraryChanges() throws IOException {
        String lib = "lib/arm64-v8a/libtest.so";
        Path old = archive(Map.of(lib, "old"));
        Path changed = archive(Map.of(lib, "new"));
        Path none = archive(Map.of());
        assertThrows(IllegalArgumentException.class, () -> PatchGenerator.checkLibraries(old, changed));
        assertThrows(IllegalArgumentException.class, () -> PatchGenerator.checkLibraries(old, none));
        assertThrows(IllegalArgumentException.class, () -> PatchGenerator.checkLibraries(none, old));
        PatchGenerator.checkLibraries(old, archive(Map.of(lib, "old", "assets/a", "new")));
    }

    /** Tinker 无差异时仍可能生成只有包描述的 APK。 */
    @Test public void rejectEmptyPatches() throws IOException {
        String meta = "assets/package_meta.txt";
        String ids = "TINKER_ID=base\nNEW_TINKER_ID=base";
        Path empty = archive(Map.of(meta, ids));
        assertThrows(IllegalArgumentException.class, () -> PatchGenerator.checkPatch(empty));
        PatchGenerator.checkPatch(archive(Map.of(meta, ids, "assets/dex_meta.txt", "classes.dex")));
        PatchGenerator.checkPatch(archive(Map.of(meta, ids, "assets/res_meta.txt", "res")));
    }

    /** 仅同一基线的补丁可传递给签名步骤。 */
    @Test public void rejectDifferentBaseIds() throws IOException {
        Path patch = archive(Map.of("assets/package_meta.txt", "TINKER_ID=a\nNEW_TINKER_ID=b",
                "assets/dex_meta.txt", "classes.dex"));
        assertThrows(IllegalArgumentException.class, () -> PatchGenerator.checkPatch(patch));
    }

    /** @return 按给定内容生成的测试 APK 路径。 */
    private Path archive(Map<String, String> entries) throws IOException {
        Path path = folder.newFile().toPath();
        try (var zip = new ZipOutputStream(Files.newOutputStream(path))) {
            for (var entry : entries.entrySet()) {
                zip.putNextEntry(new ZipEntry(entry.getKey()));
                zip.write(entry.getValue().getBytes(UTF_8));
                zip.closeEntry();
            }
        }
        return path;
    }
}
