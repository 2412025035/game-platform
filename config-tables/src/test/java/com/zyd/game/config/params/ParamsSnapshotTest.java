package com.zyd.game.config.params;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * {@link ParamsSnapshot} 的契约：只认字符串、错误带行号、判重按 {@code (表, 键)} 而不是拼串。
 *
 * <p><b>为什么这几条值得守</b>：这份文件是导表工具与 GM 共用的入口，而它有两个入口
 * （磁盘文件 / 上传内容）。解析规则一旦分叉，表现是「工具说这行没问题、GM 说非法」，
 * 而两边的报错都只指自己那一侧，很难对上是同一行。
 */
public class ParamsSnapshotTest {

    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    @Test
    public void readsOneEntryPerLineAndSkipsBlankLines() throws IOException {
        Path file = folder.newFile("params.jsonl").toPath();
        Files.writeString(file, String.join("\n",
                "{\"table\":\"activity\",\"key\":\"openCost\",\"value\":\"200\"}",
                "",
                "{\"table\":\"item\",\"key\":\"flushIntervalMs\",\"value\":\"1200\"}",
                ""), StandardCharsets.UTF_8);

        List<ParamEntry> rows = ParamsSnapshot.read(file);

        assertEquals(2, rows.size());
        assertEquals("activity", rows.get(0).table());
        assertEquals("200", rows.get(0).value());
        assertEquals("item", rows.get(1).table());
    }

    @Test
    public void rejectsBareNumbersBecauseTheyHideTheOriginalText() {
        try {
            ParamsSnapshot.parse("params.jsonl",
                    "{\"table\":\"activity\",\"key\":\"openCost\",\"value\":200}");
            fail("裸数字必须拒绝：接受它会让 1000 与 1e3 变成同一个值，读起来分不清是谁写的");
        } catch (IOException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("第 1 行"));
            assertTrue(expected.getMessage(), expected.getMessage().contains("必须是字符串"));
        }
    }

    @Test
    public void rejectsMissingFieldAndNamesTheLine() {
        try {
            ParamsSnapshot.parse("上传的 file 字段",
                    "{\"table\":\"activity\",\"key\":\"openCost\",\"value\":\"200\"}\n"
                            + "{\"table\":\"activity\",\"value\":\"300\"}");
            fail("缺字段必须拒绝");
        } catch (IOException expected) {
            assertTrue("要指到出错的那一行，实际：" + expected.getMessage(),
                    expected.getMessage().contains("第 2 行"));
            assertTrue(expected.getMessage(), expected.getMessage().contains("缺字段 key"));
        }
    }

    @Test
    public void rejectsIllegalTableShape() throws IOException {
        try {
            ParamsSnapshot.parse("params.jsonl",
                    "{\"table\":\"activity; DROP TABLE x\",\"key\":\"k\",\"value\":\"1\"}");
            fail("表名形态不合法必须拒绝（它进的是 SQL 与报告）");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("配置表名不合法"));
        }
    }

    @Test
    public void uniqueSortedOrdersByTableThenKeyAndRejectsDuplicates() {
        List<ParamEntry> rows = List.of(
                new ParamEntry("item", "b", "2"),
                new ParamEntry("activity", "z", "1"),
                new ParamEntry("activity", "a", "0"));

        List<ParamEntry> sorted = ParamsSnapshot.uniqueSorted(rows);

        assertEquals("activity.a", sorted.get(0).id());
        assertEquals("activity.z", sorted.get(1).id());
        assertEquals("item.b", sorted.get(2).id());
    }

    @Test
    public void duplicateKeyIsRejectedWithBothValues() {
        try {
            ParamsSnapshot.uniqueSorted(List.of(
                    new ParamEntry("activity", "openCost", "200"),
                    new ParamEntry("activity", "openCost", "180")));
            fail("同一键两次必须拒绝：取后者会让同一份文件两次导出的结果不同");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("同一键出现了两次"));
            assertTrue(expected.getMessage(), expected.getMessage().contains("200"));
            assertTrue(expected.getMessage(), expected.getMessage().contains("180"));
        }
    }

    @Test
    public void dotInsideNamesDoesNotCreateAFalseDuplicate() {
        // a.b + c 与 a + b.c 拼串都是 "a.b.c"，但它们是两个不同的参数 —— 判重必须按两个字段比。
        List<ParamEntry> rows = ParamsSnapshot.uniqueSorted(List.of(
                new ParamEntry("a.b", "c", "1"),
                new ParamEntry("a", "b.c", "2")));

        assertEquals(2, rows.size());
    }

    @Test
    public void missingFileIsReportedWithThePath() throws IOException {
        Path absent = folder.getRoot().toPath().resolve("nope.jsonl");
        try {
            ParamsSnapshot.read(absent);
            fail("文件不存在必须报错，而不是当成空快照（空快照会让发布什么都不做且看起来成功）");
        } catch (IOException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("nope.jsonl"));
        }
    }
}
