package com.zyd.game.misc.appconfig;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.util.List;
import java.util.Optional;

import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

import com.zyd.game.jdbc.Jdbc;
import com.zyd.game.misc.PlatformConfigFixture;

/**
 * <b>{@code app_config} 的真库用例</b>：单键改 / 删 / 版本 bump / 类型校验 / 整批替换。
 *
 * <h2>为什么必须连真库</h2>
 * 这里守的是「值、版本、记录三者同一事务」这条不变量 —— 假库给不出「{@code SELECT ... FOR UPDATE}
 * 锁住版本行」与「{@code ON DUPLICATE KEY UPDATE} 的受影响行数」的真实行为，
 * 而那两件正是「版本单调」与「不会留下历史行」的全部依据。
 *
 * <h2>夹具</h2>
 * 建库与建表由 {@link PlatformConfigFixture} 负责，测试库 {@code platform_test_appconfig}。
 * 缺 {@code -Dplatform.db.properties} 时整类跳过。
 */
public class JdbcAppConfigStoreTest {

    private static final String DATABASE = "platform_test_appconfig";

    private static final String ENV = "dev";

    private static Jdbc jdbc;

    private static JdbcAppConfigStore store;

    private static JdbcAppConfigWriter writer;

    @BeforeClass
    public static void openDatabase() {
        jdbc = PlatformConfigFixture.open(DATABASE);
        store = new JdbcAppConfigStore(jdbc, ENV);
        writer = new JdbcAppConfigWriter(jdbc);
    }

    @Before
    public void cleanTables() {
        jdbc.update("DELETE FROM app_config");
        jdbc.update("DELETE FROM app_config_version");
        jdbc.update("DELETE FROM app_config_publish");
    }

    @Test
    public void putWritesTheRowAndBumpsVersion() {
        AppConfigEntry entry = writer.put(ENV, AppConfigEntry.Scope.BIZ, "item", "flushIntervalMs",
                "1200", AppConfigEntry.ValueType.LONG, false, "alice", "调刷库节奏");

        assertEquals("1200", entry.value());
        assertEquals(1, store.all().size());
        Optional<AppConfigEntry> reloaded = store.value(AppConfigEntry.Scope.BIZ, "item", "flushIntervalMs");
        assertTrue(reloaded.isPresent());
        assertEquals("谁改的要落在行上（没有覆盖层了）", "alice", reloaded.get().updatedBy());
        assertEquals("调刷库节奏", reloaded.get().reason());
        assertEquals(1200L, reloaded.get().longValue());

        assertTrue("写值必须 bump 版本，否则按版本轮询的进程永远看不到这次改动", store.version() > 0);
        assertEquals("单键改也要留变更记录", 1, count("app_config_publish"));
        assertEquals("gm:single", jdbc.query("SELECT Source FROM app_config_publish", rs -> rs.getString(1)).get(0));
    }

    @Test
    public void versionIsMonotonicAcrossWrites() {
        writer.put(ENV, AppConfigEntry.Scope.BIZ, "item", "a", "1", AppConfigEntry.ValueType.INT,
                false, "alice", "");
        long first = store.version();
        writer.put(ENV, AppConfigEntry.Scope.BIZ, "item", "b", "2", AppConfigEntry.ValueType.INT,
                false, "alice", "");

        assertTrue("版本必须单调递增（轮询靠它判断有没有变），first=" + first + " second=" + store.version(),
                store.version() > first);
    }

    @Test
    public void putIsUpsertNotInsertNewRow() {
        writer.put(ENV, AppConfigEntry.Scope.BIZ, "item", "a", "1", AppConfigEntry.ValueType.INT,
                false, "alice", "");
        writer.put(ENV, AppConfigEntry.Scope.BIZ, "item", "a", "2", AppConfigEntry.ValueType.INT,
                false, "bob", "");

        assertEquals("同一键只有一行（upsert）", 1, count("app_config"));
        AppConfigEntry entry = store.value(AppConfigEntry.Scope.BIZ, "item", "a").orElseThrow();
        assertEquals("2", entry.value());
        assertEquals("行上保留最后一次改的人；历史在 app_config_publish", "bob", entry.updatedBy());
        assertEquals("两次改两条记录", 2, count("app_config_publish"));
    }

    @Test
    public void deleteRemovesTheRowAndBumpsVersion() {
        writer.put(ENV, AppConfigEntry.Scope.BIZ, "item", "a", "1", AppConfigEntry.ValueType.INT,
                false, "alice", "");
        long before = store.version();

        assertTrue(writer.delete(ENV, AppConfigEntry.Scope.BIZ, "item", "a", "alice", "下线"));

        assertTrue("删掉 = 这个键不存在（读它的代码走默认值）",
                store.value(AppConfigEntry.Scope.BIZ, "item", "a").isEmpty());
        assertTrue(store.version() > before);
        assertEquals(2, count("app_config_publish"));
    }

    @Test
    public void deleteMissingKeyReportsFalseAndDoesNotBumpVersion() {
        writer.put(ENV, AppConfigEntry.Scope.BIZ, "item", "a", "1", AppConfigEntry.ValueType.INT,
                false, "alice", "");
        long before = store.version();

        assertFalse(writer.delete(ENV, AppConfigEntry.Scope.BIZ, "item", "nope", "alice", ""));

        assertEquals("删不到就不该制造一次假的版本变化（会让所有进程白拉一遍）",
                before, store.version());
        assertEquals("也不该多一条记录", 1, count("app_config_publish"));
    }

    @Test
    public void invalidValueForTypeIsRejectedBeforeWriting() {
        // DEBUG=tru 被 Boolean.parseBoolean 静默变成 false —— 这张表存在的主要理由就是挡住它。
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> writer.put(ENV, AppConfigEntry.Scope.ENV, "debug", "enabled", "tru",
                        AppConfigEntry.ValueType.BOOL, true, "alice", ""));
        assertTrue(e.getMessage(), e.getMessage().contains("BOOL"));
        assertEquals("被拒的写入不能留行", 0, count("app_config"));
        assertEquals(0, count("app_config_publish"));
        assertEquals(0L, store.version());
    }

    @Test
    public void boolAcceptsCommonSpellingsAndNormalizes() {
        for (String truthy : List.of("true", "1", "yes", "on", "TRUE")) {
            AppConfigEntry entry = writer.put(ENV, AppConfigEntry.Scope.ENV, "debug", "enabled",
                    truthy, AppConfigEntry.ValueType.BOOL, true, "alice", "");
            assertEquals("输入 " + truthy + " 应规范成 true", "true", entry.value());
            assertTrue(entry.boolValue());
        }
        for (String falsy : List.of("false", "0", "no", "off")) {
            AppConfigEntry entry = writer.put(ENV, AppConfigEntry.Scope.ENV, "debug", "enabled",
                    falsy, AppConfigEntry.ValueType.BOOL, true, "alice", "");
            assertEquals("false", entry.value());
            assertFalse(entry.boolValue());
        }
    }

    @Test
    public void scopesAreSeparated() {
        writer.put(ENV, AppConfigEntry.Scope.ENV, "debug", "level", "INFO",
                AppConfigEntry.ValueType.STRING, true, "alice", "");
        writer.put(ENV, AppConfigEntry.Scope.BIZ, "item", "flushIntervalMs", "1200",
                AppConfigEntry.ValueType.LONG, false, "alice", "");

        assertEquals("all() 两类都返回", 2, store.all().size());
        assertEquals(1, store.all(AppConfigEntry.Scope.ENV).size());
        assertEquals(1, store.all(AppConfigEntry.Scope.BIZ).size());
        assertEquals("level", store.all(AppConfigEntry.Scope.ENV).get(0).key());
    }

    @Test
    public void publishReplacesTheWholeSetAndDeletesMissingKeys() {
        writer.put(ENV, AppConfigEntry.Scope.BIZ, "item", "old", "1", AppConfigEntry.ValueType.INT,
                false, "alice", "");

        long batch = writer.publish(ENV,
                List.of(entry(AppConfigEntry.Scope.BIZ, "item", "keep", "2")),
                List.of(new AppConfigWriter.Key(AppConfigEntry.Scope.BIZ, "item", "old")),
                "params.jsonl", "a".repeat(64), 1, "alice", "整表替换", System.currentTimeMillis());

        assertTrue(batch > 0);
        assertEquals("只剩文件里的那个键", 1, count("app_config"));
        assertTrue(store.value(AppConfigEntry.Scope.BIZ, "item", "keep").isPresent());
        assertTrue("文件里没有的键要删掉", store.value(AppConfigEntry.Scope.BIZ, "item", "old").isEmpty());

        List<Integer> counts = jdbc.query(
                "SELECT RowsWritten, RowsDeleted FROM app_config_publish WHERE BatchVersion = ?",
                rs -> List.of(rs.getInt(1), rs.getInt(2)), batch).get(0);
        assertEquals(Integer.valueOf(1), counts.get(0));
        assertEquals(Integer.valueOf(1), counts.get(1));
    }

    @Test
    public void versionIsZeroBeforeAnyWrite() {
        assertEquals("从未写过时版本是 0（不是异常）", 0L, store.version());
        assertTrue(store.all().isEmpty());
    }

    // ------------------------------------------------------------------ 夹具

    private static AppConfigEntry entry(AppConfigEntry.Scope scope, String group, String key, String value) {
        return new AppConfigEntry(ENV, scope, group, key, value, AppConfigEntry.ValueType.INT,
                false, "export", "导出", 1L, 0L);
    }

    private static int count(String table) {
        return jdbc.query("SELECT COUNT(*) AS C FROM " + table, rs -> rs.getInt("C")).get(0);
    }
}
