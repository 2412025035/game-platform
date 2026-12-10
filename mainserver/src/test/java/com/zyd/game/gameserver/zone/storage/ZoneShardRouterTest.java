package com.zyd.game.gameserver.zone.storage;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import org.junit.Test;

import com.zyd.game.gameserver.zone.InMemorySqlExecutor;
import com.zyd.game.gameserver.zone.config.ZoneConfig;
import com.zyd.game.gameserver.zone.config.ZoneMergeRecord;
import com.zyd.game.gameserver.zone.config.ZoneUnitConfig;
import com.zyd.game.gameserver.zone.config.ZoneTopologySnapshot;
import com.zyd.game.jdbc.SqlExecutor;

/**
 * {@link ZoneShardRouter} 的口径（纯逻辑，不需要真实库）。
 *
 * <h2>为什么值得单独测</h2>
 * 区服级数据（活动、排行榜、世界 Boss、区服计数器）按 {@code zoneId} 路由。
 * 路由错了不会抛异常：库存在、表存在、SQL 成功，只是那些行属于<b>另一个合服单元</b>。
 * 三类错误必须各有用例钉住：<b>未知区号</b>、<b>已合服老区的重定向</b>、<b>库别名没登记</b>。
 *
 * <h2>敏感性（1:1）</h2>
 * 把 {@link ZoneShardRouter#targetOf(long)} 改成固定返回第一个单元的库 →
 * {@link #routesEachZoneToItsUnitsDb()} 红（8 服拿到 7 服的库）。
 */
public class ZoneShardRouterTest {

    private static final long T0 = 1_700_000_000_000L;

    @Test
    public void routesEachZoneToItsUnitsDb() {
        ZoneTopologySnapshot snapshot = snapshot(
                unit(70, "zone_db_70", zone(7, "s7", 70)),
                unit(71, "zone_db_71", zone(8, "s8", 71)));
        Map<String, SqlExecutor> byAlias = executors("zone_db_70", "zone_db_71");
        ZoneShardRouter router = new ZoneShardRouter(() -> snapshot, lookup(byAlias), "user_rank");

        assertEquals("zone_db_70.user_rank", router.targetOf(7));
        assertEquals("zone_db_71.user_rank", router.targetOf(8));
        assertSame("同一目标每次拿到同一个执行器（DbManager 已缓存）",
                byAlias.get("zone_db_70"), router.databaseFor(router.targetOf(7)));
        assertSame(byAlias.get("zone_db_71"), router.databaseOf(8));
    }

    @Test
    public void mergedAwayZoneUsesTheRedirectIndex() {
        ZoneTopologySnapshot snapshot = snapshot(
                Collections.singletonList(merge(3, 70, 7)),
                unit(70, "zone_db_70", zone(7, "s7", 70)));
        ZoneShardRouter router = new ZoneShardRouter(() -> snapshot,
                lookup(executors("zone_db_70")), "user_rank");

        assertEquals("老区 3 已并入单元 70，必须落到 zone_db_70",
                "zone_db_70.user_rank", router.targetOf(3));
    }

    @Test
    public void unknownZoneIsRejectedInsteadOfFallingBack() {
        ZoneTopologySnapshot snapshot = snapshot(unit(70, "zone_db_70", zone(7, "s7", 70)));
        ZoneShardRouter router = new ZoneShardRouter(() -> snapshot,
                lookup(executors("zone_db_70")), "user_rank");

        try {
            router.targetOf(999);
            fail("未知区号必须抛，绝不能回落到默认库或别的单元");
        } catch (IllegalStateException expected) {
            assertTrue("消息要带 zoneId：" + expected.getMessage(), expected.getMessage().contains("999"));
        }
    }

    @Test
    public void nonPositiveOrTooLargeZoneIdIsRejected() {
        ZoneShardRouter router = new ZoneShardRouter(ZoneTopologySnapshot::empty,
                lookup(executors()), "user_rank");

        for (long zoneId : new long[]{0L, -1L, (long) Integer.MAX_VALUE + 1L}) {
            try {
                router.targetOf(zoneId);
                fail("非法区号必须抛：" + zoneId);
            } catch (IllegalArgumentException expected) {
                assertTrue(expected.getMessage().contains(String.valueOf(zoneId)));
            }
        }
    }

    @Test
    public void executorLookupFailureIsWrappedWithZoneAndAlias() {
        ZoneTopologySnapshot snapshot = snapshot(unit(70, "zone_db_70", zone(7, "s7", 70)));
        Function<String, SqlExecutor> lookup = alias -> {
            throw new IllegalStateException("没有这个库：" + alias);
        };
        ZoneShardRouter router = new ZoneShardRouter(() -> snapshot, lookup, "user_rank");

        assertEquals("targetOf 只拼目标，不取执行器", "zone_db_70.user_rank", router.targetOf(7));

        try {
            router.databaseFor("zone_db_70.user_rank");
            fail("取不到执行器必须抛");
        } catch (IllegalStateException expected) {
            assertTrue("消息要带目标：" + expected.getMessage(),
                    expected.getMessage().contains("zone_db_70.user_rank"));
            assertTrue("原始异常不能被吞：" + expected.getCause(),
                    expected.getCause() != null && expected.getCause().getMessage().contains("没有这个库"));
        }
    }

    @Test
    public void snapshotIsReReadEveryCallSoHotReloadIsVisible() {
        ZoneTopologySnapshot before = snapshot(unit(70, "zone_db_old", zone(7, "s7", 70)));
        ZoneTopologySnapshot after = snapshot(unit(70, "zone_db_new", zone(7, "s7", 70)));
        AtomicReference<ZoneTopologySnapshot> current = new AtomicReference<ZoneTopologySnapshot>(before);
        ZoneShardRouter router = new ZoneShardRouter(current::get,
                lookup(executors("zone_db_old", "zone_db_new")), "user_rank");

        assertEquals("zone_db_old.user_rank", router.targetOf(7));
        current.set(after);
        assertEquals("热更换快照后必须立刻生效", "zone_db_new.user_rank", router.targetOf(7));
    }

    @Test
    public void zoneDbNameOfResolvesTheAliasWithoutTable() {
        ZoneTopologySnapshot snapshot = snapshot(unit(70, "zone_db_70", zone(7, "s7", 70)));
        ZoneShardRouter router = new ZoneShardRouter(() -> snapshot,
                lookup(executors("zone_db_70")), "user_rank");

        assertEquals("zone_db_70", router.zoneDbNameOf(7));
    }

    @Test
    public void targetOfReadsSnapshotOnce() {
        AtomicInteger reads = new AtomicInteger();
        ZoneTopologySnapshot snapshot = snapshot(unit(70, "zone_db_70", zone(7, "s7", 70)));
        ZoneShardRouter router = new ZoneShardRouter(() -> {
            reads.incrementAndGet();
            return snapshot;
        }, lookup(executors("zone_db_70")), "user_rank");

        assertEquals("zone_db_70.user_rank", router.targetOf(7));
        assertEquals("一次路由只能读一个快照版本：两次读会在热更时拼出跨版本的库名",
                1, reads.get());
    }

    @Test
    public void allTargetIdsCoversEveryUnitOfThisProcess() {
        ZoneTopologySnapshot snapshot = snapshot(
                unit(70, "zone_db_70", zone(7, "s7", 70)),
                unit(71, "zone_db_71", zone(8, "s8", 71)));
        ZoneShardRouter router = new ZoneShardRouter(() -> snapshot,
                lookup(executors("zone_db_70", "zone_db_71")), "c_zonecounter");

        assertEquals("建表要覆盖每个单元的库（只建第一个会让另一个单元在运行期报「表不存在」）",
                Arrays.asList("zone_db_70.c_zonecounter", "zone_db_71.c_zonecounter"),
                router.allTargetIds());
    }

    @Test
    public void allTargetIdsRejectsUnitsWithoutZoneDbName() {
        ZoneTopologySnapshot snapshot = snapshot(unit(70, "   ", zone(7, "s7", 70)));
        ZoneShardRouter router = new ZoneShardRouter(() -> snapshot,
                lookup(executors()), "c_zonecounter");

        try {
            router.allTargetIds();
            fail("库别名为空必须抛：跳过它会让那个单元缺表");
        } catch (IllegalStateException expected) {
            assertTrue("消息要带 unitId：" + expected.getMessage(), expected.getMessage().contains("70"));
        }
    }

    @Test
    public void defaultTargetIsTheFirstUnitsDb() {
        ZoneTopologySnapshot snapshot = snapshot(
                unit(70, "zone_db_70", zone(7, "s7", 70)),
                unit(71, "zone_db_71", zone(8, "s8", 71)));
        ZoneShardRouter router = new ZoneShardRouter(() -> snapshot,
                lookup(executors("zone_db_70", "zone_db_71")), "user_rank");

        assertEquals("zone_db_70.user_rank", router.defaultTargetId());
    }

    @Test
    public void emptySnapshotIsRejected() {
        ZoneShardRouter router = new ZoneShardRouter(ZoneTopologySnapshot::empty,
                lookup(executors()), "user_rank");

        try {
            router.targetOf(7);
            fail("空快照里没有单元，必须抛");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("7"));
        }
    }

    @Test
    public void camelCaseTableNameIsRejectedAtConstruction() {
        try {
            new ZoneShardRouter(ZoneTopologySnapshot::empty, lookup(executors()), "C_ZoneCounter");
            fail("驼峰表名必须构造期就拒绝：Windows 上它被折叠成小写，Linux 上会找不到表");
        } catch (IllegalArgumentException expected) {
            assertTrue("消息要原样报出传进来的名字：" + expected.getMessage(),
                    expected.getMessage().contains("C_ZoneCounter"));
        }
    }

    // ------------------------------------------------------------------ 夹具

    private static ZoneConfig zone(int zoneId, String name, int resourceId) {
        return new ZoneConfig(zoneId, name, 0, resourceId, new Date(T0), true, false,
                0, 1000, 5000, new Date(0L), new Date(4_000_000_000_000L),
                new Date(0L), new Date(4_000_000_000_000L),
                "", "", new Date(T0),
                Collections.<String>emptySet(), 0);
    }

    private static ZoneUnitConfig unit(int id, String zoneDbName, ZoneConfig... zones) {
        ZoneUnitConfig config = new ZoneUnitConfig(id, zoneDbName, "cache_redis1", null);
        for (ZoneConfig zone : zones) {
            config.addZoneConfig(zone);
        }
        return config;
    }

    private static ZoneMergeRecord merge(int fromZoneId, int toUnitId, int toZoneId) {
        return new ZoneMergeRecord("merge-" + fromZoneId, new Date(T0),
                Collections.<Integer>emptyList(), toUnitId,
                Collections.singletonList(toZoneId), Collections.singletonList(fromZoneId), true);
    }

    private static ZoneTopologySnapshot snapshot(ZoneUnitConfig... units) {
        return snapshot(null, units);
    }

    private static ZoneTopologySnapshot snapshot(List<ZoneMergeRecord> merges, ZoneUnitConfig... units) {
        List<ZoneConfig> zones = new ArrayList<ZoneConfig>();
        for (ZoneUnitConfig unit : units) {
            zones.addAll(unit.getZoneConfigList());
        }
        return ZoneTopologySnapshot.of(zones, merges, null);
    }

    private static Map<String, SqlExecutor> executors(String... aliases) {
        Map<String, SqlExecutor> byAlias = new LinkedHashMap<String, SqlExecutor>();
        for (String alias : aliases) {
            byAlias.put(alias, new InMemorySqlExecutor(alias));
        }
        return byAlias;
    }

    private static Function<String, SqlExecutor> lookup(Map<String, SqlExecutor> byAlias) {
        return alias -> {
            SqlExecutor executor = byAlias.get(alias);
            if (executor == null) {
                throw new IllegalStateException("没有这个库：" + alias + " 已登记=" + byAlias.keySet());
            }
            return executor;
        };
    }
}
