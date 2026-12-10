package com.zyd.game.gameserver.zone.storage;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import org.junit.Test;

import com.zyd.game.gameserver.zone.InMemorySqlExecutor;
import com.zyd.game.gameserver.zone.config.ZoneConfig;
import com.zyd.game.gameserver.zone.config.ZoneResourceConfig;
import com.zyd.game.gameserver.zone.config.ZoneTopologySnapshot;
import com.zyd.game.jdbc.SqlExecutor;

/**
 * {@link ZoneDbRouter} 的口径（纯逻辑，不需要真实库）。
 *
 * <h2>为什么值得单独测</h2>
 * 路由错了不会抛异常：库存在、表存在、SQL 成功，只是那些行属于<b>另一个合服单元</b>。
 * 所以在测试环境（通常只有一个单元）里永远命中，上线后表现为「A 服的活动配置出现在 B 服」。
 * 三类错误必须各有用例钉住：<b>未知单元</b>、<b>库别名为空</b>、<b>库别名没登记</b>。
 *
 * <h2>敏感性（1:1）</h2>
 * 把 {@link ZoneDbRouter#zoneDbNameOf} 里「单元为 null 就抛」改成返回第一个单元的库名 →
 * {@link #unknownUnitIsRejectedInsteadOfFallingBackToAnotherZone()} 红
 * （此时 {@code unitId=999} 会拿到 70 的库，读到别的服的数据）。
 */
public class ZoneDbRouterTest {

    private static final long T0 = 1_700_000_000_000L;

    @Test
    public void routesEachUnitToItsOwnZoneDb() {
        ZoneTopologySnapshot snapshot = snapshot(
                unit(70, "zone_db_70", zone(7, "s7", 70)),
                unit(71, "zone_db_71", zone(8, "s8", 71)));
        Map<String, SqlExecutor> byAlias = executors("zone_db_70", "zone_db_71");
        ZoneDbRouter router = new ZoneDbRouter(() -> snapshot, lookup(byAlias));

        assertEquals("zone_db_70", router.zoneDbNameOf(70));
        assertEquals("zone_db_71", router.zoneDbNameOf(71));
        assertSame("同一单元每次拿到同一个执行器（DbManager 已缓存）",
                byAlias.get("zone_db_70"), router.executorOf(70));
        assertSame(byAlias.get("zone_db_71"), router.executorOf(71));
    }

    @Test
    public void unknownUnitIsRejectedInsteadOfFallingBackToAnotherZone() {
        ZoneTopologySnapshot snapshot = snapshot(unit(70, "zone_db_70", zone(7, "s7", 70)));
        ZoneDbRouter router = new ZoneDbRouter(() -> snapshot, lookup(executors("zone_db_70")));

        try {
            router.executorOf(999);
            fail("未知 unitId 必须抛，绝不能回落到默认库或别的单元");
        } catch (IllegalStateException expected) {
            assertTrue("消息要带 unitId：" + expected.getMessage(), expected.getMessage().contains("999"));
            assertTrue("消息要列出本机已加载的单元：" + expected.getMessage(),
                    expected.getMessage().contains("70"));
        }
    }

    @Test
    public void unitWithoutZoneDbNameIsRejected() {
        ZoneTopologySnapshot snapshot = snapshot(unit(70, "   ", zone(7, "s7", 70)));
        ZoneDbRouter router = new ZoneDbRouter(() -> snapshot, lookup(executors("zone_db_70")));

        try {
            router.executorOf(70);
            fail("库别名为空必须抛：猜一个库名等于把数据写到别处");
        } catch (IllegalStateException expected) {
            assertTrue("消息要带 unitId：" + expected.getMessage(), expected.getMessage().contains("70"));
            assertTrue("消息要点明库别名未配置：" + expected.getMessage(),
                    expected.getMessage().contains("ZoneDbName"));
        }
    }

    @Test
    public void executorLookupFailureIsWrappedWithUnitId() {
        ZoneTopologySnapshot snapshot = snapshot(unit(70, "zone_db_70", zone(7, "s7", 70)));
        // 模拟「库别名没在 DbManager 登记」：DbManager 抛的消息里没有 unitId
        Function<String, SqlExecutor> lookup = alias -> {
            throw new IllegalStateException("没有这个库：" + alias);
        };
        ZoneDbRouter router = new ZoneDbRouter(() -> snapshot, lookup);

        try {
            router.executorOf(70);
            fail("取不到执行器必须抛，不能返回 null 让调用方空指针");
        } catch (IllegalStateException expected) {
            assertTrue("消息要带 unitId：" + expected.getMessage(), expected.getMessage().contains("70"));
            assertTrue("消息要带库别名：" + expected.getMessage(), expected.getMessage().contains("zone_db_70"));
            assertTrue("原始异常不能被吞：" + expected.getCause(),
                    expected.getCause() != null && expected.getCause().getMessage().contains("没有这个库"));
        }
    }

    @Test
    public void nullExecutorIsRejected() {
        ZoneTopologySnapshot snapshot = snapshot(unit(70, "zone_db_70", zone(7, "s7", 70)));
        ZoneDbRouter router = new ZoneDbRouter(() -> snapshot, alias -> null);

        try {
            router.executorOf(70);
            fail("查找返回 null 必须抛");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("70"));
        }
    }

    @Test
    public void nonPositiveUnitIdIsRejected() {
        ZoneTopologySnapshot snapshot = snapshot(unit(70, "zone_db_70", zone(7, "s7", 70)));
        ZoneDbRouter router = new ZoneDbRouter(() -> snapshot, lookup(executors("zone_db_70")));

        for (int unitId : new int[]{0, -1}) {
            try {
                router.zoneDbNameOf(unitId);
                fail("unitId <= 0 必须抛：" + unitId);
            } catch (IllegalArgumentException expected) {
                assertTrue("消息要带 unitId：" + expected.getMessage(),
                        expected.getMessage().contains(String.valueOf(unitId)));
            }
        }
    }

    @Test
    public void snapshotIsReReadEveryCallSoHotReloadIsVisible() {
        ZoneTopologySnapshot before = snapshot(unit(70, "zone_db_old", zone(7, "s7", 70)));
        ZoneTopologySnapshot after = snapshot(unit(70, "zone_db_new", zone(7, "s7", 70)));
        AtomicReference<ZoneTopologySnapshot> current = new AtomicReference<ZoneTopologySnapshot>(before);
        Map<String, SqlExecutor> byAlias = executors("zone_db_old", "zone_db_new");
        ZoneDbRouter router = new ZoneDbRouter(current::get, lookup(byAlias));

        assertEquals("zone_db_old", router.zoneDbNameOf(70));
        current.set(after);
        assertEquals("热更换快照后必须立刻生效（缓存快照 = 合服后仍然写旧库）",
                "zone_db_new", router.zoneDbNameOf(70));
        assertSame(byAlias.get("zone_db_new"), router.executorOf(70));
    }

    @Test
    public void emptySnapshotIsRejected() {
        ZoneDbRouter router = new ZoneDbRouter(ZoneTopologySnapshot::empty, lookup(executors()));

        try {
            router.executorOf(70);
            fail("空快照里没有单元，必须抛");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("70"));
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

    private static ZoneResourceConfig unit(int id, String zoneDbName, ZoneConfig... zones) {
        ZoneResourceConfig config = new ZoneResourceConfig(id, zoneDbName, "cache_redis1", null);
        for (ZoneConfig zone : zones) {
            config.addZoneConfig(zone);
        }
        return config;
    }

    private static ZoneTopologySnapshot snapshot(ZoneResourceConfig... units) {
        List<ZoneConfig> zones = new java.util.ArrayList<ZoneConfig>();
        for (ZoneResourceConfig unit : units) {
            zones.addAll(unit.getZoneConfigList());
        }
        return ZoneTopologySnapshot.of(zones, null, null);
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
