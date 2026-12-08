package com.zyd.game.config.runtime;

import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * <b>产物清单与装载的守卫用例</b>：确定性、防篡改、缺文件、缺表。
 *
 * <p>这些用例不依赖 Luban，也不依赖仓库里的真实产物 —— 它们守的是
 * 「清单机制本身」是否还成立。真实产物的端到端在 mainserver 的
 * {@code ConfigTablesInitialTest} 里。
 */
public class ConfigManifestTest {

    @Test
    public void writeIsDeterministicAndReadable() throws IOException {
        Path dir = Files.createTempDirectory("manifest-");
        byte[] a = "{\"id\":1}".getBytes(StandardCharsets.UTF_8);
        byte[] b = "{\"id\":2}".getBytes(StandardCharsets.UTF_8);
        Files.write(dir.resolve("item_tbcurrency.json"), a);
        Files.write(dir.resolve("item_tbstuff.json"), b);

        // 故意乱序写入，清单必须自己排序，保证同一份数据两次导出逐字节相同。
        ConfigManifest.write(dir, List.of(
                new ConfigManifest.Entry("stuff", "item_tbstuff.json", ConfigManifest.sha256Hex(b), b.length),
                new ConfigManifest.Entry("currency", "item_tbcurrency.json", ConfigManifest.sha256Hex(a), a.length)));
        String first = Files.readString(dir.resolve(ConfigManifest.FILE_NAME));

        ConfigManifest.write(dir, List.of(
                new ConfigManifest.Entry("currency", "item_tbcurrency.json", ConfigManifest.sha256Hex(a), a.length),
                new ConfigManifest.Entry("stuff", "item_tbstuff.json", ConfigManifest.sha256Hex(b), b.length)));
        String second = Files.readString(dir.resolve(ConfigManifest.FILE_NAME));
        assertEquals("清单内容必须与输入顺序无关", first, second);

        List<ConfigManifest.Entry> entries = ConfigManifest.verify(dir, List.of("currency", "stuff"));
        assertEquals(2, entries.size());
        assertEquals("currency", entries.get(0).table());
    }

    @Test
    public void rejectsTamperedContent() throws IOException {
        Path dir = singleFileProduct("1234");
        Files.writeString(dir.resolve("item_tbcurrency.json"), "12345", StandardCharsets.UTF_8);
        try {
            ConfigManifest.verify(dir, List.of());
            fail("内容被改过却通过校验");
        } catch (ConfigTableException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("哈希不符")
                    || e.getMessage().contains("字节数不符"));
        }
    }

    @Test
    public void rejectsMissingManifest() throws IOException {
        Path dir = Files.createTempDirectory("manifest-missing-");
        try {
            ConfigManifest.verify(dir, List.of());
            fail("没有清单却通过校验");
        } catch (ConfigTableException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("清单不存在"));
        }
    }

    @Test
    public void rejectsMissingRequiredTable() throws IOException {
        Path dir = singleFileProduct("x");
        try {
            ConfigManifest.verify(dir, List.of("prop"));
            fail("缺表却通过校验");
        } catch (ConfigTableException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("没有本进程需要的表"));
        }
    }

    @Test
    public void snapshotIdIsStableForSameContent() throws IOException {
        Path dir = singleFileProduct("same");
        String first = ConfigManifest.snapshotId(dir);
        ConfigManifest.write(dir, ConfigManifest.read(dir));
        assertEquals("同一份产物重写清单后快照标识必须不变", first, ConfigManifest.snapshotId(dir));
    }

    private static Path singleFileProduct(String content) throws IOException {
        Path dir = Files.createTempDirectory("manifest-one-");
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        Files.write(dir.resolve("item_tbcurrency.json"), bytes);
        ConfigManifest.write(dir, List.of(
                new ConfigManifest.Entry("currency", "item_tbcurrency.json",
                        ConfigManifest.sha256Hex(bytes), bytes.length)));
        return dir;
    }
}
