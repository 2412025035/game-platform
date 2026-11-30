package com.zyd.game.config.export;

import com.zyd.game.config.schema.ConfigProblem;
import com.zyd.game.config.schema.TableDescriptor;
import org.junit.After;
import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * {@link ConfigExporter} 的用例：整批导出、清单、确定性、以及「有问题就不导出」。
 *
 * <p>确定性（同一份输入两次导出字节相同）是所有 diff 与 hash 校验的前提，
 * 所以它在这里被单独钉住，而不是靠「应该不会变」。
 */
public class ConfigExporterTest {

    private Path outDir;

    @After
    public void cleanup() throws IOException {
        if (outDir != null && Files.exists(outDir)) {
            try (var paths = Files.walk(outDir)) {
                paths.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
    }

    private static SheetSource source(SheetGrid... grids) {
        return workbook -> List.of(grids);
    }

    private static ConfigChecker.Result check(SheetGrid... grids) throws IOException {
        TableDescriptor table = new TableDescriptor("item.prop", "test.xlsx", List.of(
                TestDescriptors.sheet("道具", "prop",
                        TestDescriptors.key("id", "编号", "int"),
                        TestDescriptors.field("name", "名字", "string")),
                TestDescriptors.sheet("基础货币", "currency",
                        TestDescriptors.key("id", "编号", "int"),
                        TestDescriptors.field("name", "名字", "string"))));
        return ConfigChecker.check(table, Path.of("test.xlsx"), source(grids));
    }

    @Test
    public void 整批导出并写清单() throws IOException {
        SheetGrid prop = TestDescriptors.table("道具", new String[]{"编号", "名字"},
                new String[]{"2", "乙"},
                new String[]{"1", "甲"});
        SheetGrid currency = TestDescriptors.table("基础货币", new String[]{"编号", "名字"},
                new String[]{"1101001", "铜钱"});
        ConfigChecker.Result checked = check(prop, currency);
        assertTrue(checked.problems().toString(), checked.ok());

        outDir = Files.createTempDirectory("cfg-export");
        ConfigExporter.Result exported = ConfigExporter.export(checked, outDir);

        assertEquals(2, exported.entries().size());
        assertEquals("currency", exported.entries().get(0).table());
        assertEquals("prop", exported.entries().get(1).table());

        String propText = Files.readString(outDir.resolve("prop.jsonl"), StandardCharsets.UTF_8);
        assertEquals("按主键排序，所以 1 在 2 前面：\n" + propText,
                "{\"id\":1,\"name\":\"甲\"}\n{\"id\":2,\"name\":\"乙\"}\n", propText);

        String manifest = Files.readString(outDir.resolve(ManifestWriter.FILE_NAME),
                StandardCharsets.UTF_8);
        assertTrue(manifest, manifest.contains("\"table\":\"currency\""));
        assertTrue(manifest, manifest.contains("\"table\":\"prop\""));
        assertTrue(manifest, manifest.contains("\"rows\":2"));
    }

    @Test
    public void 两次导出字节完全相同() throws IOException {
        SheetGrid prop = TestDescriptors.table("道具", new String[]{"编号", "名字"},
                new String[]{"1", "甲"});
        SheetGrid currency = TestDescriptors.table("基础货币", new String[]{"编号", "名字"},
                new String[]{"1101001", "铜钱"});
        ConfigChecker.Result checked = check(prop, currency);

        outDir = Files.createTempDirectory("cfg-export");
        ConfigExporter.export(checked, outDir);
        byte[] firstFile = Files.readAllBytes(outDir.resolve("prop.jsonl"));
        byte[] firstManifest = Files.readAllBytes(outDir.resolve(ManifestWriter.FILE_NAME));

        ConfigExporter.export(checked, outDir);

        assertArrayEquals(firstFile, Files.readAllBytes(outDir.resolve("prop.jsonl")));
        assertArrayEquals("清单也必须确定：不含时间戳", firstManifest,
                Files.readAllBytes(outDir.resolve(ManifestWriter.FILE_NAME)));
    }

    @Test
    public void 只有警告时仍然导出() throws IOException {
        // 公式单元格是警告（缓存值通常是对的），不能因为它拦住整批导出 ——
        // 实测真实工作簿每张表都有几十到几百个公式。
        SheetGrid prop = new SheetGrid("test.xlsx", "道具",
                TestDescriptors.table("道具", new String[]{"编号", "名字"},
                        new String[]{"1", "甲"}).rows(),
                List.of(ConfigProblem.warning("test.xlsx", "道具", 3, "", null, "公式单元格")),
                List.of());
        SheetGrid currency = TestDescriptors.table("基础货币", new String[]{"编号", "名字"},
                new String[]{"1101001", "铜钱"});
        ConfigChecker.Result checked = check(prop, currency);

        assertTrue("只有警告时应算通过", checked.ok());
        assertEquals(1, checked.warnings().size());
        assertEquals(0, checked.errors().size());

        outDir = Files.createTempDirectory("cfg-export");
        ConfigExporter.Result exported = ConfigExporter.export(checked, outDir);

        assertEquals(2, exported.entries().size());
        assertTrue(Files.exists(outDir.resolve("prop.jsonl")));
    }

    @Test
    public void 有问题时拒绝导出() throws IOException {
        // 「上限」是 int，这里填了非数字 → 单表校验报错 → 不应产出任何文件。
        TableDescriptor table = new TableDescriptor("item.prop", "test.xlsx", List.of(
                TestDescriptors.sheet("道具", "prop",
                        TestDescriptors.key("id", "编号", "int"),
                        TestDescriptors.field("limit", "物品上限", "int"))));
        SheetGrid grid = TestDescriptors.table("道具", new String[]{"编号", "物品上限"},
                new String[]{"1", "abc"});
        ConfigChecker.Result checked = ConfigChecker.check(table, Path.of("test.xlsx"), source(grid));
        assertFalse(checked.ok());

        outDir = Files.createTempDirectory("cfg-export");
        try {
            ConfigExporter.export(checked, outDir);
            fail("有问题时必须拒绝导出");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("拒绝导出"));
        }
        assertFalse("拒绝导出时不应留下任何文件",
                Files.exists(outDir.resolve("prop.jsonl")));
        assertFalse(Files.exists(outDir.resolve(ManifestWriter.FILE_NAME)));
    }

    @Test
    public void 两个Sheet产出同一个table时报错() throws IOException {
        TableDescriptor table = new TableDescriptor("item.prop", "test.xlsx", List.of(
                TestDescriptors.sheet("道具", "prop", TestDescriptors.key("id", "编号", "int")),
                TestDescriptors.sheet("基础货币", "prop", TestDescriptors.key("id", "编号", "int"))));
        SheetGrid prop = TestDescriptors.table("道具", new String[]{"编号"}, new String[]{"1"});
        SheetGrid currency = TestDescriptors.table("基础货币", new String[]{"编号"},
                new String[]{"1101001"});

        ConfigChecker.Result checked = ConfigChecker.check(table, Path.of("test.xlsx"),
                source(prop, currency));

        assertFalse(checked.ok());
        assertTrue(checked.problems().toString(),
                checked.problems().toString().contains("产出同一个 table"));
    }
}
