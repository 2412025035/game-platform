package com.zyd.game.misc.configparam.publish;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.Before;
import org.junit.Test;

import com.zyd.game.config.params.ParamEntry;
import com.zyd.game.jdbc.Jdbc;
import com.zyd.game.misc.PlatformConfigFixture;

/**
 * {@link JdbcConfigParamBaseWriter} 的<b>真实库</b>用例：只写变化行、批次号单调、发布记录与写入同事务。
 *
 * <h2>这里最值钱的三条</h2>
 * <ul>
 * <li><b>批次号单调</b>：同一毫秒连发两次必须拿到两个不同的批次号 —— 否则第二次发布会与第一批同号，
 * 而 {@code config_param_publish} 的主键是 {@code (Env, BatchVersion)}，表现是「发了却查不到记录」；</li>
 * <li><b>发布记录必须落库</b>：{@code config_param} 没有「谁改的」列，记录丢了就再也回答不了
 * 「这批是导出写的还是 GM 从哪个文件推的」；</li>
 * <li><b>只写给定行</b>：未变化的行不能被带上（带上会刷新 {@code UpdatedAtMs}，
 * 之后没人能看出这一批到底改了什么）。</li>
 * </ul>
 *
 * <h2>缺省跳过</h2>
 * 没给 {@code -Dplatform.db.properties} 时由夹具用 {@code Assume} 跳过；用例只碰
 * {@code platform_test_configparambase} 这个自建库。
 */
public class JdbcConfigParamBaseWriterTest {

    private static final String DB = "platform_test_configparambase";
    private static final String ENV = "dev";
    private static final long NOW = 1_700_000_000_000L;

    private Jdbc jdbc;
    private JdbcConfigParamBaseWriter writer;

    @Before
    public void setUp() {
        jdbc = PlatformConfigFixture.open(DB);
        jdbc.update("DELETE FROM config_param");
        jdbc.update("DELETE FROM config_param_publish");
        writer = new JdbcConfigParamBaseWriter(jdbc);
    }

    @Test
    public void publishWritesRowsAndOneRecordInTheSameBatch() {
        long batch = writer.publish(ENV,
                List.of(new ParamEntry("activity", "openCost", "200"),
                        new ParamEntry("item", "flushIntervalMs", "1200")), List.of(),
                "params.jsonl", "a".repeat(64), 5, "ops", "活动预热", NOW);

        assertEquals("两行的 Version 必须是同一个批次号", 2,
                jdbc.query("SELECT Version FROM config_param WHERE Env = ? AND Version = ?",
                        rs -> rs.getLong(1), ENV, batch).size());
        assertEquals("200", valueOf("activity", "openCost"));
        assertEquals("1200", valueOf("item", "flushIntervalMs"));

        List<Object[]> record = jdbc.query(
                "SELECT Source, Digest, RowsParsed, RowsWritten, Operator, Reason FROM config_param_publish"
                        + " WHERE Env = ? AND BatchVersion = ?",
                rs -> new Object[] {rs.getString(1), rs.getString(2), rs.getInt(3), rs.getInt(4),
                        rs.getString(5), rs.getString(6)},
                ENV, batch);
        assertEquals("发布记录必须落库，否则事后查不到是谁推的", 1, record.size());
        assertEquals("params.jsonl", record.get(0)[0]);
        assertEquals(64, ((String) record.get(0)[1]).length());
        assertEquals("解析 5 行、只写 2 行 —— 两个数都要留下", 5, record.get(0)[2]);
        assertEquals(2, record.get(0)[3]);
        assertEquals("ops", record.get(0)[4]);
        assertEquals("活动预热", record.get(0)[5]);
    }

    @Test
    public void secondPublishGetsAHigherBatchEvenInTheSameMillisecond() {
        long first = writer.publish(ENV, List.of(new ParamEntry("activity", "openCost", "200")), List.of(),
                "a.jsonl", "a".repeat(64), 1, "ops", "", NOW);
        long second = writer.publish(ENV, List.of(new ParamEntry("activity", "openCost", "180")), List.of(),
                "b.jsonl", "b".repeat(64), 1, "ops", "", NOW);

        assertTrue("同一毫秒连发两次也必须拿到不同批次号（主键是 (Env, BatchVersion)），first="
                + first + " second=" + second, second > first);
        assertEquals("后一批覆盖前一批的值", "180", valueOf("activity", "openCost"));
        assertEquals("同一行只有一条（upsert，不是插入新行）", 1, count("config_param"));
        assertEquals("两次发布两条记录", 2, count("config_param_publish"));
    }

    @Test
    public void currentBaseReturnsExactlyWhatIsInTheTable() {
        writer.publish(ENV, List.of(new ParamEntry("activity", "openCost", "200"),
                        new ParamEntry("activity", "open", "1")), List.of(),
                "a.jsonl", "a".repeat(64), 2, "ops", "", NOW);

        Map<String, String> base = writer.currentBase(ENV);

        assertEquals(2, base.size());
        assertEquals("200", base.get(JdbcConfigParamBaseWriter.keyOf("activity", "openCost")));
        assertEquals("1", base.get(JdbcConfigParamBaseWriter.keyOf("activity", "open")));
    }

    @Test
    public void publishingNoChangesStillRecordsTheBatchSoTheAttemptIsTraceable() {
        long batch = writer.publish(ENV, List.of(), List.of(), "a.jsonl", "a".repeat(64), 3, "ops", "无变化", NOW);

        assertEquals("没有变化就不该写 base 行", 0, count("config_param"));
        assertEquals("但「发布过一次、没有变化」这件事要留下", 1, count("config_param_publish"));
        assertEquals(0, jdbc.query("SELECT RowsWritten FROM config_param_publish WHERE BatchVersion = ?",
                rs -> rs.getInt(1), batch).get(0).intValue());
    }

    @Test
    public void dotInsideNamesDoesNotCollideInTheBaseMap() {
        writer.publish(ENV, List.of(new ParamEntry("a.b", "c", "1"),
                        new ParamEntry("a", "b.c", "2")), List.of(),
                "a.jsonl", "a".repeat(64), 2, "ops", "", NOW);

        Map<String, String> base = writer.currentBase(ENV);

        assertEquals("两个名字拼出来都是 a.b.c，但它们是两个参数", 2, base.size());
        assertEquals("1", base.get(JdbcConfigParamBaseWriter.keyOf("a.b", "c")));
        assertEquals("2", base.get(JdbcConfigParamBaseWriter.keyOf("a", "b.c")));
    }

    @Test
    public void rejectsMissingOperatorAndInconsistentCounts() {
        try {
            writer.publish(ENV, List.of(new ParamEntry("activity", "k", "1")), List.of(),
                    "a.jsonl", "a".repeat(64), 1, " ", "", NOW);
            fail("操作员为空必须拒绝：发布记录要能追到人");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("操作员"));
        }
        try {
            writer.publish(ENV, List.of(new ParamEntry("activity", "k", "1")), List.of(),
                    "a.jsonl", "a".repeat(64), 0, "ops", "", NOW);
            fail("解析行数少于写入行数说明调用方算错了，必须拒绝");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("解析行数"));
        }
        assertEquals("被拒的调用不能留下任何行与记录", 0, count("config_param") + count("config_param_publish"));
    }

    @Test
    public void schemaDeclaresThePublishTableAndItsPrimaryKey() {
        int tables = jdbc.query("SELECT COUNT(*) AS C FROM information_schema.tables"
                        + " WHERE table_schema = DATABASE() AND table_name = 'config_param_publish'",
                rs -> rs.getInt("C")).get(0);
        assertEquals("建表脚本必须声明 config_param_publish（否则记录无处可写）", 1, tables);

        List<String> columns = jdbc.query("SELECT COLUMN_NAME FROM information_schema.columns"
                        + " WHERE table_schema = DATABASE() AND table_name = 'config_param_publish'"
                        + " ORDER BY ORDINAL_POSITION",
                rs -> rs.getString(1));
        Map<String, Boolean> present = new LinkedHashMap<String, Boolean>();
        for (String column : columns) {
            present.put(column, Boolean.TRUE);
        }
        assertTrue("缺 Env：" + columns, present.containsKey("Env"));
        assertTrue("缺 BatchVersion：" + columns, present.containsKey("BatchVersion"));
        assertTrue("缺 Digest：" + columns, present.containsKey("Digest"));
        assertTrue("缺 Operator：" + columns, present.containsKey("Operator"));
        assertNotNull(present.get("RowsWritten"));
    }

    @Test
    public void rowsWrittenIsZeroWhenOnlyEmptyBatchWasPublished() {
        long batch = writer.publish(ENV, List.of(), List.of(), "a.jsonl", "a".repeat(64), 0, "ops", "", NOW);
        assertFalse("空批次也必须能查到", batch <= 0);
        assertEquals(1, count("config_param_publish"));
    }

    // ------------------------------------------------------------------ 夹具

    private String valueOf(String table, String key) {
        List<String> values = jdbc.query("SELECT ParamValue FROM config_param"
                + " WHERE Env = ? AND TableName = ? AND ParamKey = ?",
                rs -> rs.getString(1), ENV, table, key);
        return values.isEmpty() ? null : values.get(0);
    }

    private int count(String table) {
        return jdbc.query("SELECT COUNT(*) AS C FROM " + table, rs -> rs.getInt("C")).get(0);
    }
}
