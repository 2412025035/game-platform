package com.zyd.game.gameserver.zone.merge;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

import org.junit.Test;

import com.zyd.game.gameserver.zone.InMemorySqlExecutor;

/**
 * {@link ZoneMergeExecutor} 与三个内置迁移器的端到端口径。
 *
 * <h2>为什么用「两个内存实例」而不是真实库</h2>
 * 要证明的是「源与目标是<b>两个彼此不可见的物理实例</b>」也能跑通 —— 本仓库没有可用的嵌入式库
 * （{@code H2} 不在依赖里、许可证也不在允许清单内），真实 MySQL 夹具在没装库的机器上会被跳过。
 * 所以用 {@link InMemorySqlExecutor} 造两套独立表空间：源库的表在目标库<b>根本不存在</b>，
 * 任何「一条 SQL 跨两个库」的写法都会立刻失败。
 *
 * <h2>敏感性（1:1）</h2>
 * ① 把 {@code ZoneMergeExecutor.merge} 里的 {@code registry.validateAgainstTables(...)} 去掉 →
 * {@link #unregisteredTableBlocksTheWholeMerge()} 红（{@code arena} 会被静默跳过，源库随后删除）；
 * ② 把 {@link ZoneMergeExecutor#normalizeTables} 里的 {@code user_z} 检查去掉 →
 * {@link #playerTablesAreRefused()} 红（玩家表会被当成服共有表搬走）。
 */
public class ZoneMergeExecutorTest {

    private static final String COUNTER = "c_zonecounter";
    private static final String GUILD = "guild";

    // ------------------------------------------------------------------ 键值四策略

    @Test
    public void sumPolicyAddsCountersAcrossTwoIsolatedDatabases() {
        InMemorySqlExecutor source = counterDb("zone_u10");
        source.insert(COUNTER, 10, "kills", 5L, null);
        source.insert(COUNTER, 10, "deaths", 7L, null);
        InMemorySqlExecutor target = counterDb("zone_u20");
        target.insert(COUNTER, 20, "kills", 10L, null);

        ZoneMergeReport report = executor(ZoneMergePolicy.MERGE_KV_SUM, counterMerger())
                .merge(new ZoneMergeContext(10, 20), source, target, Arrays.asList(COUNTER));

        assertEquals("同键相加：10 + 5", 15L, counterValue(target, "kills"));
        assertEquals("源独有的键补入目标单元", 7L, counterValue(target, "deaths"));
        assertEquals("目标单元里不应出现源单元 id 的行", 0L, counterValueOrZero(target, "deaths", 10));
        assertEquals("读 2 行", 2L, report.tables().get(0).rowsRead());
        assertEquals("写 2 行（1 更新 + 1 插入）", 2L, report.tables().get(0).rowsWritten());
        assertEquals("迁移器不删源（源库由运维在合服后删除）", 2, source.count(COUNTER));
    }

    @Test
    public void maxPolicyKeepsLargerValue() {
        InMemorySqlExecutor source = counterDb("zone_u10");
        source.insert(COUNTER, 10, "best", 50L, null);
        source.insert(COUNTER, 10, "new", 9L, null);
        InMemorySqlExecutor target = counterDb("zone_u20");
        target.insert(COUNTER, 20, "best", 30L, null);

        executor(ZoneMergePolicy.MERGE_KV_MAX, counterMerger())
                .merge(new ZoneMergeContext(10, 20), source, target, Arrays.asList(COUNTER));

        assertEquals("取较大值", 50L, counterValue(target, "best"));
        assertEquals("目标没有的键照常插入", 9L, counterValue(target, "new"));
    }

    @Test
    public void keepTargetPolicyPreservesTargetAndAddsSourceOnlyKeys() {
        InMemorySqlExecutor source = counterDb("zone_u10");
        source.insert(COUNTER, 10, "switch", 1L, null);
        source.insert(COUNTER, 10, "extra", 3L, null);
        InMemorySqlExecutor target = counterDb("zone_u20");
        target.insert(COUNTER, 20, "switch", 0L, null);

        executor(ZoneMergePolicy.MERGE_KV_KEEP_TARGET, counterMerger())
                .merge(new ZoneMergeContext(10, 20), source, target, Arrays.asList(COUNTER));

        assertEquals("目标优先，源的值被丢弃", 0L, counterValue(target, "switch"));
        assertEquals("源独有的键补入", 3L, counterValue(target, "extra"));
    }

    @Test
    public void resetPolicyClearsTargetStateWithoutCopyingSource() {
        InMemorySqlExecutor source = counterDb("zone_u10");
        source.insert(COUNTER, 10, "kills", 5L, null);
        InMemorySqlExecutor target = counterDb("zone_u20");
        target.insert(COUNTER, 20, "kills", 10L, null);
        target.insert(COUNTER, 20, "deaths", 4L, null);

        ZoneMergeReport report = executor(ZoneMergePolicy.MERGE_KV_RESET, counterMerger())
                .merge(new ZoneMergeContext(10, 20), source, target, Arrays.asList(COUNTER));

        assertEquals("新周期起点：目标旧状态清空", 0, target.count(COUNTER));
        assertEquals("源侧不搬运", 0L, report.tables().get(0).rowsRead());
        assertEquals("删除 2 行", 2L, report.tables().get(0).rowsWritten());
    }

    @Test
    public void carriedColumnsAreCopiedOnInsertOnly() {
        InMemorySqlExecutor source = counterDb("zone_u10");
        source.insert(COUNTER, 10, "kills", 5L, "2027-01-01 00:00:00");
        source.insert(COUNTER, 10, "deaths", 2L, "2027-02-02 00:00:00");
        InMemorySqlExecutor target = counterDb("zone_u20");
        target.insert(COUNTER, 20, "kills", 1L, "2026-01-01 00:00:00");

        executor(ZoneMergePolicy.MERGE_KV_SUM, counterMerger())
                .merge(new ZoneMergeContext(10, 20), source, target, Arrays.asList(COUNTER));

        Object[] kills = target.rowWhere(COUNTER, "Key", "kills");
        assertEquals("已有的键只改数值列，过期时间保持目标自己的", "2026-01-01 00:00:00", kills[3]);
        Object[] deaths = target.rowWhere(COUNTER, "Key", "deaths");
        assertEquals("新插入的键带上源的过期时间", "2027-02-02 00:00:00", deaths[3]);
    }

    // ------------------------------------------------------------------ 拷贝三策略

    @Test
    public void copyByGlobalIdCopiesEveryRowAndRewritesZoneColumn() {
        InMemorySqlExecutor source = guildDb("zone_u10");
        source.insert(GUILD, 1L, 10, "甲会");
        source.insert(GUILD, 2L, 10, "乙会");
        InMemorySqlExecutor target = guildDb("zone_u20");

        ZoneMergeReport report = executor(ZoneMergePolicy.COPY_BY_GLOBAL_ID, copyMerger())
                .merge(new ZoneMergeContext(10, 20), source, target, Arrays.asList(GUILD));

        assertEquals(2, target.count(GUILD));
        assertEquals("单元列改写为目标单元", 20, ((Number) target.rowWhere(GUILD, "Id", 1L)[1]).intValue());
        assertEquals(2L, report.tables().get(0).rowsWritten());
    }

    @Test
    public void copyWithUniqueRenameSuffixesConflictingNames() {
        InMemorySqlExecutor source = guildDb("zone_u10");
        source.insert(GUILD, 1L, 10, "甲会");
        source.insert(GUILD, 2L, 10, "乙会");
        InMemorySqlExecutor target = guildDb("zone_u20");
        target.insert(GUILD, 9L, 20, "甲会");

        ZoneMergeReport report = executor(ZoneMergePolicy.COPY_WITH_UNIQUE_RENAME, copyMerger())
                .merge(new ZoneMergeContext(10, 20), source, target, Arrays.asList(GUILD));

        assertEquals(3, target.count(GUILD));
        assertNotNull("冲突的公会要改名后仍然存在", target.rowWhere(GUILD, "Name", "甲会.S10"));
        assertNotNull("不冲突的公会保持原名", target.rowWhere(GUILD, "Name", "乙会"));
        assertTrue("报表要能看出改了几个名：" + report.tables().get(0).note(),
                report.tables().get(0).note().contains("重名改名 1 个"));
    }

    @Test
    public void keepOriginalZonePreservesOriginalZoneColumn() {
        InMemorySqlExecutor source = new InMemorySqlExecutor("zone_u10")
                .createTable("first_kill", "Id", "ZoneId", "Name");
        source.insert("first_kill", 1L, 10, "首杀");
        InMemorySqlExecutor target = new InMemorySqlExecutor("zone_u20")
                .createTable("first_kill", "Id", "ZoneId", "Name");

        executorFor(ZoneMergePolicy.KEEP_ORIGINAL_ZONE, "first_kill", copyMerger())
                .merge(new ZoneMergeContext(10, 20), source, target, Arrays.asList("first_kill"));

        Object[] row = target.rowWhere("first_kill", "Id", 1L);
        assertNotNull(row);
        assertEquals("永久荣誉保留原区号：合服后仍能看出它来自 10 服", 10, ((Number) row[1]).intValue());
    }

    @Test
    public void copyPagesThroughMoreRowsThanOneBatch() {
        InMemorySqlExecutor source = guildDb("zone_u10");
        for (int i = 1; i <= 7; i++) {
            source.insert(GUILD, (long) i, 10, "会" + i);
        }
        InMemorySqlExecutor target = guildDb("zone_u20");

        ZoneMergeReport report = executor(ZoneMergePolicy.COPY_BY_GLOBAL_ID, copyMerger())
                .merge(new ZoneMergeContext(10, 20, 3), source, target, Arrays.asList(GUILD));

        assertEquals("7 行要跨 3 批（3/3/1）全部搬完", 7, target.count(GUILD));
        assertEquals(7L, report.tables().get(0).rowsRead());
        assertEquals(7L, report.tables().get(0).rowsWritten());
        long limitStatements = source.executedSql().stream()
                .filter(sql -> sql.toLowerCase().contains("limit ?")).count();
        assertEquals("分页读源库（每批一次 SELECT）", 3L, limitStatements);
    }

    // ------------------------------------------------------------------ 阻断与红线

    @Test
    public void unregisteredTableBlocksTheWholeMerge() {
        InMemorySqlExecutor source = guildDb("zone_u10");
        source.createTable("arena_rank", "ZoneId", "Rank");
        source.insert(GUILD, 1L, 10, "甲会");
        InMemorySqlExecutor target = guildDb("zone_u20");

        try {
            executor(ZoneMergePolicy.COPY_BY_GLOBAL_ID, copyMerger())
                    .merge(new ZoneMergeContext(10, 20), source, target, Arrays.asList(GUILD, "arena_rank"));
            fail("库里有表没登记合服策略时必须中止 —— 否则源库删掉后这张表的数据永久丢失");
        } catch (IllegalStateException expected) {
            assertTrue("消息要点名漏网的表：" + expected.getMessage(),
                    expected.getMessage().contains("arena_rank"));
        }
        assertEquals("预检失败时一行都不该写", 0, target.count(GUILD));
    }

    @Test
    public void registeredTableWithoutMergerIsRejectedInsteadOfSkipped() {
        InMemorySqlExecutor source = guildDb("zone_u10");
        source.insert(GUILD, 1L, 10, "甲会");
        InMemorySqlExecutor target = guildDb("zone_u20");
        ZoneMergeRegistry registry = registry(
                ZoneMergeParticipant.of(GUILD, ZoneMergePolicy.COPY_BY_GLOBAL_ID, "公会"));

        try {
            new ZoneMergeExecutor(registry, Collections.<String, ZoneTableMerger>emptyMap())
                    .merge(new ZoneMergeContext(10, 20), source, target, Arrays.asList(GUILD));
            fail("登记了策略却没配迁移器必须抛：跳过等于数据丢失");
        } catch (IllegalStateException expected) {
            assertTrue("消息要带表名：" + expected.getMessage(), expected.getMessage().contains(GUILD));
            assertTrue("消息要带策略：" + expected.getMessage(),
                    expected.getMessage().contains(ZoneMergePolicy.COPY_BY_GLOBAL_ID.name()));
        }
        assertEquals(0, target.count(GUILD));
    }

    @Test
    public void playerTablesAreRefused() {
        InMemorySqlExecutor source = new InMemorySqlExecutor("zone_u10");
        InMemorySqlExecutor target = new InMemorySqlExecutor("zone_u20");

        try {
            executor(ZoneMergePolicy.COPY_BY_GLOBAL_ID, copyMerger())
                    .merge(new ZoneMergeContext(10, 20), source, target, Arrays.asList("user_z7"));
            fail("合服器绝不触碰 user_z* 玩家库：玩家资产 1 原始服 = 1 独立库、终身 0 迁移");
        } catch (IllegalStateException expected) {
            // 只断言「含表名」会被「未登记策略」那条异常也满足（同样是 IllegalStateException）——
            // 必须断言到玩家库红线自己的措辞，否则删掉红线这条用例照样绿。
            assertTrue("消息要点明是玩家库红线：" + expected.getMessage(),
                    expected.getMessage().contains("拒绝搬运玩家库表"));
        }
    }

    @Test
    public void unsealedRegistryIsRejected() {
        InMemorySqlExecutor source = guildDb("zone_u10");
        InMemorySqlExecutor target = guildDb("zone_u20");
        ZoneMergeRegistry registry = ZoneMergeRegistry.empty();
        registry.register(ZoneMergeParticipant.of(GUILD, ZoneMergePolicy.COPY_BY_GLOBAL_ID, "公会"));

        try {
            new ZoneMergeExecutor(registry, Collections.singletonMap(GUILD, copyMerger()))
                    .merge(new ZoneMergeContext(10, 20), source, target, Arrays.asList(GUILD));
            fail("注册表未封印必须抛：合服期间还能登记会让新表漏合");
        } catch (IllegalStateException expected) {
            assertTrue("消息要点明封印：" + expected.getMessage(), expected.getMessage().contains("封印"));
        }
    }

    @Test
    public void mergersNeverEmitCrossDatabaseSql() {
        InMemorySqlExecutor source = guildDb("zone_u10");
        source.insert(GUILD, 1L, 10, "甲会");
        InMemorySqlExecutor target = guildDb("zone_u20");

        executor(ZoneMergePolicy.COPY_BY_GLOBAL_ID, copyMerger())
                .merge(new ZoneMergeContext(10, 20), source, target, Arrays.asList(GUILD));

        Pattern crossDb = Pattern.compile("(?is)\\b(from|into|update|join)\\s+[A-Za-z0-9_`]+\\s*\\.");
        for (String sql : source.executedSql()) {
            assertFalse("源库上出现了跨库 SQL：" + sql, crossDb.matcher(sql).find());
        }
        for (String sql : target.executedSql()) {
            assertFalse("目标库上出现了跨库 SQL：" + sql, crossDb.matcher(sql).find());
        }
        assertFalse("用例必须真的执行过 SQL（否则这条断言是空转）", source.executedSql().isEmpty());
    }

    @Test
    public void settleAndResetRunsSettlementBeforeClearing() {
        InMemorySqlExecutor source = new InMemorySqlExecutor("zone_u10")
                .createTable("arena_rank", "ZoneId", "Rank");
        source.insert("arena_rank", 10, 1);
        InMemorySqlExecutor target = new InMemorySqlExecutor("zone_u20")
                .createTable("arena_rank", "ZoneId", "Rank");
        target.insert("arena_rank", 20, 1);

        AtomicBoolean settlementSawOldRank = new AtomicBoolean(false);
        ZoneMergeRegistry registry = registry(
                ZoneMergeParticipant.of("arena_rank", ZoneMergePolicy.SETTLE_AND_RESET, "竞技场名次"));
        ZoneMergeExecutor executor = new ZoneMergeExecutor(registry, Collections.singletonMap(
                "arena_rank",
                new SettleAndResetTableMerger("ZoneId",
                        () -> settlementSawOldRank.set(target.count("arena_rank") == 1))));

        executor.merge(new ZoneMergeContext(10, 20), source, target, Arrays.asList("arena_rank"));

        assertTrue("结算必须在清空之前跑（否则该发的奖没发）", settlementSawOldRank.get());
        assertEquals("清空目标单元旧名次", 0, target.count("arena_rank"));
        assertEquals("源侧不搬运", 1, source.count("arena_rank"));
    }

    @Test
    public void mismatchedMergerForPolicyIsRejected() {
        InMemorySqlExecutor source = counterDb("zone_u10");
        InMemorySqlExecutor target = counterDb("zone_u20");

        try {
            executor(ZoneMergePolicy.COPY_BY_GLOBAL_ID, counterMerger())
                    .merge(new ZoneMergeContext(10, 20), source, target, Arrays.asList(COUNTER));
            fail("键值迁移器服务拷贝策略必须抛：否则会按错误的键值语义覆盖数据");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("KvCounterTableMerger"));
        }
    }

    // ------------------------------------------------------------------ 夹具

    private static InMemorySqlExecutor counterDb(String name) {
        return new InMemorySqlExecutor(name).createTable(COUNTER, "ZoneId", "Key", "Counter", "ExpireDatetime");
    }

    private static InMemorySqlExecutor guildDb(String name) {
        return new InMemorySqlExecutor(name).createTable(GUILD, "Id", "ZoneId", "Name");
    }

    private static KvCounterTableMerger counterMerger() {
        return new KvCounterTableMerger("ZoneId", "Key", "Counter", "ExpireDatetime");
    }

    private static CopyTableMerger copyMerger() {
        return new CopyTableMerger("ZoneId", "Name", "Id");
    }

    private static ZoneMergeRegistry registry(ZoneMergeParticipant... participants) {
        ZoneMergeRegistry registry = ZoneMergeRegistry.empty();
        for (ZoneMergeParticipant participant : participants) {
            registry.register(participant);
        }
        registry.seal();
        return registry;
    }

    private static ZoneMergeExecutor executor(ZoneMergePolicy policy, ZoneTableMerger merger) {
        String table = merger instanceof KvCounterTableMerger ? COUNTER
                : (merger instanceof SettleAndResetTableMerger ? "arena_rank" : GUILD);
        return executorFor(policy, table, merger);
    }

    private static ZoneMergeExecutor executorFor(ZoneMergePolicy policy, String table, ZoneTableMerger merger) {
        ZoneMergeRegistry registry = registry(ZoneMergeParticipant.of(table, policy, "测试表"));
        Map<String, ZoneTableMerger> mergers = new LinkedHashMap<String, ZoneTableMerger>();
        mergers.put(table, merger);
        return new ZoneMergeExecutor(registry, mergers);
    }

    private static long counterValue(InMemorySqlExecutor db, String key) {
        Object[] row = db.rowWhere(COUNTER, "Key", key);
        assertNotNull("目标库缺少这个键：" + key, row);
        return ((Number) row[2]).longValue();
    }

    private static long counterValueOrZero(InMemorySqlExecutor db, String key, int zoneId) {
        List<Object[]> rows = db.rows(COUNTER);
        for (Object[] row : rows) {
            if (key.equals(row[1]) && ((Number) row[0]).intValue() == zoneId) {
                return ((Number) row[2]).longValue();
            }
        }
        return 0L;
    }
}
