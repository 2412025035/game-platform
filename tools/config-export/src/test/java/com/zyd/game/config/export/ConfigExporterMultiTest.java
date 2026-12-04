package com.zyd.game.config.export;

import com.zyd.game.config.schema.TableDescriptor;
import org.junit.After;
import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * <b>一次导出多个工作簿</b>：清单必须合成一份，且「没重导的产物」不能因此丢掉条目。
 *
 * <p>这是 config-studio 的核心风险点：每个工作簿各写一次清单，后一次会覆盖前一次的条目，
 * 而产物文件还在磁盘上 —— 加载时就会报「清单里少一张表」，看起来像产物坏了。
 */
public class ConfigExporterMultiTest {

    private Path outDir;

    @After
    public void cleanup() throws IOException {
        if (outDir != null && Files.exists(outDir)) {
            try (var paths = Files.walk(outDir)) {
                paths.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
    }

    private static ConfigChecker.Result checkCurrency(String[]... rows) throws IOException {
        TableDescriptor table = new TableDescriptor("item.currency", "currency.xlsx", List.of(
                TestDescriptors.sheet("基础货币", "currency",
                        TestDescriptors.key("id", "编号", "int"),
                        TestDescriptors.field("name", "名字", "string"))));
        SheetGrid grid = TestDescriptors.table("基础货币", new String[]{"编号", "名字"}, rows);
        return ConfigChecker.check(table, Path.of("currency.xlsx"), workbook -> List.of(grid));
    }

    private static ConfigChecker.Result checkStuff(String[]... rows) throws IOException {
        TableDescriptor table = new TableDescriptor("item.stuff", "stuff.xlsx", List.of(
                TestDescriptors.sheet("材料", "stuff",
                        TestDescriptors.key("id", "编号", "int"),
                        TestDescriptors.field("name", "名字", "string"))));
        SheetGrid grid = TestDescriptors.table("材料", new String[]{"编号", "名字"}, rows);
        return ConfigChecker.check(table, Path.of("stuff.xlsx"), workbook -> List.of(grid));
    }

    private String manifest() throws IOException {
        return Files.readString(outDir.resolve(ManifestWriter.FILE_NAME), StandardCharsets.UTF_8);
    }

    @Test
    public void 两个工作簿合成一份清单() throws IOException {
        outDir = Files.createTempDirectory("cfg-multi");

        ConfigExporter.Result exported = ConfigExporter.exportAll(List.of(
                checkCurrency(new String[]{"1101001", "铜钱"}),
                checkStuff(new String[]{"2500001", "牧草"})), outDir);

        assertEquals(2, exported.entries().size());
        assertEquals(2, exported.changedTables().size());
        assertTrue(manifest(), manifest().contains("\"table\":\"currency\""));
        assertTrue(manifest(), manifest().contains("\"table\":\"stuff\""));
    }

    @Test
    public void 只重导一个工作簿时另一张表的条目仍保留() throws IOException {
        outDir = Files.createTempDirectory("cfg-multi");
        ConfigExporter.exportAll(List.of(
                checkCurrency(new String[]{"1101001", "铜钱"}),
                checkStuff(new String[]{"2500001", "牧草"})), outDir);

        // 第二次只导 currency：stuff 的产物还在磁盘上，清单里必须还有它。
        ConfigExporter.Result second = ConfigExporter.exportAll(
                List.of(checkCurrency(new String[]{"1101001", "铜钱"}, new String[]{"1101002", "银两"})),
                outDir);

        assertEquals("清单要带上没重导的 stuff", 2, second.entries().size());
        assertTrue(manifest(), manifest().contains("\"table\":\"stuff\""));
        assertTrue("stuff 的文件不该被删", Files.exists(outDir.resolve("stuff.jsonl")));
        assertEquals(List.of("currency"), second.changedTables());
    }

    @Test
    public void 目录里没有的产物不会留在清单里() throws IOException {
        outDir = Files.createTempDirectory("cfg-multi");
        ConfigExporter.exportAll(List.of(
                checkCurrency(new String[]{"1101001", "铜钱"}),
                checkStuff(new String[]{"2500001", "牧草"})), outDir);

        Files.delete(outDir.resolve("stuff.jsonl"));
        ConfigExporter.Result again = ConfigExporter.exportAll(
                List.of(checkCurrency(new String[]{"1101001", "铜钱"})), outDir);

        assertEquals("删掉的产物不该再有清单条目（否则加载时报「清单里有、文件没有」）",
                1, again.entries().size());
        assertFalse(manifest(), manifest().contains("\"table\":\"stuff\""));
    }

    @Test
    public void 内容没变时changed为空() throws IOException {
        outDir = Files.createTempDirectory("cfg-multi");
        ConfigExporter.exportAll(List.of(checkCurrency(new String[]{"1101001", "铜钱"})), outDir);

        ConfigExporter.Result second = ConfigExporter.exportAll(
                List.of(checkCurrency(new String[]{"1101001", "铜钱"})), outDir);

        assertTrue("内容没变时不该报「已变」：" + second.changedTables(),
                second.changedTables().isEmpty());
    }

    @Test
    public void 两个工作簿产出同一个产物名时报错() throws IOException {
        TableDescriptor other = new TableDescriptor("item.other", "other.xlsx", List.of(
                TestDescriptors.sheet("基础货币", "currency",
                        TestDescriptors.key("id", "编号", "int"),
                        TestDescriptors.field("name", "名字", "string"))));
        SheetGrid grid = TestDescriptors.table("基础货币", new String[]{"编号", "名字"},
                new String[]{"1101003", "元宝"});
        ConfigChecker.Result duplicate = ConfigChecker.check(other, Path.of("other.xlsx"),
                workbook -> List.of(grid));

        outDir = Files.createTempDirectory("cfg-multi");
        try {
            ConfigExporter.exportAll(List.of(
                    checkCurrency(new String[]{"1101001", "铜钱"}), duplicate), outDir);
            fail("两个工作簿产出同一个产物名必须报错：文件会互相覆盖");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("currency"));
        }
        assertFalse("报错时不应留下产物", Files.exists(outDir.resolve("currency.jsonl")));
    }
}
