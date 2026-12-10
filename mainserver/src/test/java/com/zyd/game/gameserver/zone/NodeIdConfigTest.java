package com.zyd.game.gameserver.zone;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.zyd.game.gameserver.config.AppConfig;
import com.zyd.game.gameserver.zone.config.ZoneConfig;
import com.zyd.game.gameserver.zone.config.ZoneResourceConfig;
import com.zyd.game.gameserver.zone.placement.PlacementRuntime;
import com.zyd.game.gameserver.zone.placement.PlacementSnapshot;
import com.zyd.game.gameserver.zone.placement.PlacementSource;
import com.zyd.game.gameserver.zone.placement.PlacementState;
import com.zyd.game.gameserver.zone.placement.UnitPlacement;

/**
 * {@link NodeIdConfig} 与 {@link LocalZoneMatcher#byNodeId(int)} 的口径（纯逻辑）。
 *
 * <h2>为什么值得单独测</h2>
 * 归属判错的两种形态都不会抛异常，只会让「本机一个区服都没有」：
 * <ul>
 *   <li><b>没配 nodeId 却继续启动</b>：跑零个区服，登录回 101，日志干净；</li>
 *   <li><b>单元的 NodeId 没回填（0）却当成某个节点</b>：两个进程同时承载同一单元，
 *       单元级数据各写一份（表现为「两边数据对不上」）。</li>
 * </ul>
 * 所以「缺失就抛」与「0 永不属于任何节点」都必须被钉住。
 *
 * <h2>敏感性（1:1）</h2>
 * 把 {@link LocalZoneMatcher#byNodeId} 里的 {@code getNodeId() == nodeId} 改成恒 {@code true} →
 * {@link #nodeMismatchIsNotLocal()} 红；把 {@link NodeIdConfig#requireNodeId} 的抛改成返回 0 →
 * {@link #missingNodeIdFailsLoudly()} 红。
 * <p>
 * 配置隔离同样做过 1:1：去掉 {@link #isolateConfig()}（不把配置目录指到不存在的类路径）时，
 * {@link #blankPropertyCountsAsMissing()} 与 {@link #missingNodeIdFailsLoudly()} 会红 ——
 * 因为它们读到的是打包进类路径的 {@code msConfig.xml} 里的 {@code <NodeId>1</NodeId>}
 * （2026-12-03 实测，2 条红）。
 */
public class NodeIdConfigTest {

    private static final long T0 = 1_700_000_000_000L;

    /**
     * 用例专用的「不存在的配置目录」。
     *
     * <p><b>为什么需要它</b>（2026-12-03 踩到）：{@link AppConfig} 的默认目录从 {@code ./config/}
     * 改成了 {@code classpath:mainserver-config/}，而那份 {@code msConfig.xml} 里有
     * {@code <NodeId>1</NodeId>}。于是本类的两条用例（空白属性、完全没配）会读到回落值，
     * 断言「未配置」直接失败 —— 失败信息看起来像「NodeIdConfig 没抛」，实际是用例环境变了。
     * 把两个配置目录属性指到这里，{@link AppConfig} 加载时找不到文件而抛，{@link NodeIdConfig}
     * 按设计把它吞成 {@code null}，才还原出用例要测的「哪里都没配」。
     */
    private static final String NO_CONFIG_PATH = "classpath:no-such-config-for-nodeid-test/";

    @Before
    public void isolateConfig() {
        System.setProperty(AppConfig.CONFIG_PATH_PROPERTY, NO_CONFIG_PATH);
        System.setProperty(AppConfig.WORKSPACE_CONFIG_PATH_PROPERTY, NO_CONFIG_PATH);
        // AppConfig 的快照是静态缓存：只改属性不重置，读到的还是上一份配置。
        AppConfig.reset();
    }

    @After
    public void restoreConfig() {
        System.clearProperty(AppConfig.CONFIG_PATH_PROPERTY);
        System.clearProperty(AppConfig.WORKSPACE_CONFIG_PATH_PROPERTY);
        System.clearProperty(NodeIdConfig.PROPERTY);
        PlacementRuntime.uninstall();
        AppConfig.reset();
    }

    @Test
    public void readsSystemProperty() {
        System.setProperty(NodeIdConfig.PROPERTY, "7");
        assertEquals(OptionalInt.of(7), NodeIdConfig.configured());
        assertEquals(7, NodeIdConfig.requireNodeId());
    }

    @Test
    public void blankPropertyCountsAsMissing() {
        System.setProperty(NodeIdConfig.PROPERTY, "  ");
        // 配置目录已被 isolateConfig() 指到不存在的路径：这里只验证「空白不算配置」，
        // 不验证回落到真实配置的情况（那属于生产配置路径）。
        assertFalse(NodeIdConfig.configured().isPresent());
    }

    @Test
    public void missingNodeIdFailsLoudly() {
        System.clearProperty(NodeIdConfig.PROPERTY);
        try {
            NodeIdConfig.requireNodeId();
            fail("没配 nodeId 必须抛：否则本机跑零个区服而日志看起来正常");
        } catch (IllegalStateException expected) {
            assertTrue("消息要指名是哪个键：" + expected.getMessage(),
                    expected.getMessage().contains(NodeIdConfig.PROPERTY));
        }
    }

    @Test
    public void invalidValuesAreRejected() {
        System.setProperty(NodeIdConfig.PROPERTY, "abc");
        try {
            NodeIdConfig.configured();
            fail("非数字必须抛");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("abc"));
        }

        System.setProperty(NodeIdConfig.PROPERTY, "0");
        try {
            NodeIdConfig.configured();
            fail("0 不是合法节点");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("必须为正"));
        }
    }

    @Test
    public void nodeIdMatchingIsLocal() {
        LocalZoneMatcher matcher = LocalZoneMatcher.byNodeId(1);

        assertTrue("单元 NodeId=1、运行期、启用 → 本机", matcher.isLocal(zone(7, 1, true, true)));
        assertFalse("单元 NodeId=2 → 不是本机", matcher.isLocal(zone(7, 2, true, true)));
    }

    @Test
    public void nodeMismatchIsNotLocal() {
        LocalZoneMatcher matcher = LocalZoneMatcher.byNodeId(1);

        assertFalse("NodeId 不匹配必须判成非本机（这条判据是唯一的归属依据）",
                matcher.isLocal(zone(7, 2, true, true)));
        assertFalse("NodeId=0（未回填）永远不属于任何节点",
                matcher.isLocal(zone(7, 0, true, true)));
    }

    @Test
    public void disabledOrOutOfWindowZonesAreNotLocal() {
        LocalZoneMatcher matcher = LocalZoneMatcher.byNodeId(1);

        assertFalse("IsUsing=0 → 不是本机", matcher.isLocal(zone(7, 1, false, true)));
        assertFalse("不在运行期 → 不是本机", matcher.isLocal(zone(7, 1, true, false)));
    }

    @Test
    public void nonPositiveNodeIdIsRejected() {
        for (int nodeId : new int[]{0, -1}) {
            try {
                LocalZoneMatcher.byNodeId(nodeId);
                fail("nodeId <= 0 必须抛：" + nodeId);
            } catch (IllegalArgumentException expected) {
                assertTrue(expected.getMessage().contains(String.valueOf(nodeId)));
            }
        }
    }

    @Test
    public void filterKeepsOrderOfLocalZones() {
        LocalZoneMatcher matcher = LocalZoneMatcher.byNodeId(1);
        List<ZoneConfig> all = Arrays.asList(zone(9, 2, true, true), zone(7, 1, true, true),
                zone(8, 1, true, true));

        List<ZoneConfig> local = matcher.filter(all);

        assertEquals(2, local.size());
        assertEquals(7, local.get(0).getZoneId());
        assertEquals(8, local.get(1).getZoneId());
        assertTrue(matcher.filter(null).isEmpty());
    }

    @Test
    public void placementOverridesStaticNodeId() {
        installPlacement(new UnitPlacement(70, 1, 1L, PlacementState.ACTIVE, Long.MAX_VALUE));
        ZoneConfig staticNode2 = zone(7, 2, true, true);

        assertTrue("归属快照说 1 号持有：即使静态 NodeId=2 也算本机",
                LocalZoneMatcher.byNodeId(1).isLocal(staticNode2));
        assertFalse("归属快照说 1 号持有：2 号不能同时持有",
                LocalZoneMatcher.byNodeId(2).isLocal(staticNode2));
    }

    @Test
    public void drainingStaysLocalForFlush() {
        installPlacement(new UnitPlacement(70, 1, 5L, PlacementState.DRAINING, Long.MAX_VALUE));

        assertTrue("DRAINING 要留着单元排空/刷库（新登录/新写由归属闸拒绝）",
                LocalZoneMatcher.byNodeId(1).isLocal(zone(7, 2, true, true)));
        assertFalse("DRAINING 期间别的节点不能加载它",
                LocalZoneMatcher.byNodeId(2).isLocal(zone(7, 2, true, true)));
    }

    @Test
    public void fencedIsNotLocal() {
        installPlacement(new UnitPlacement(70, 1, 6L, PlacementState.FENCED, 0L));

        assertFalse("FENCED 要卸载（旧主不再持有）",
                LocalZoneMatcher.byNodeId(1).isLocal(zone(7, 1, true, true)));
    }

    @Test
    public void unknownPlacementFallsBackToStatic() {
        installPlacement(new UnitPlacement(70, 0, 0L, PlacementState.UNKNOWN, 0L));

        assertTrue("UNKNOWN（没有租约行/没结论）回落静态 NodeId=1",
                LocalZoneMatcher.byNodeId(1).isLocal(zone(7, 1, true, true)));
        assertFalse(LocalZoneMatcher.byNodeId(2).isLocal(zone(7, 1, true, true)));
    }

    private static void installPlacement(UnitPlacement placement) {
        PlacementSource source = new PlacementSource() {
            @Override
            public PlacementSnapshot load() {
                return new PlacementSnapshot(1L, T0, "test", Map.of(Integer.valueOf(placement.unitId()), placement));
            }

            @Override
            public String name() {
                return "test";
            }
        };
        PlacementRuntime runtime = new PlacementRuntime(source, 60_000L, 1, () -> T0, message -> { });
        runtime.refreshNow();
        PlacementRuntime.uninstall();
        PlacementRuntime.install(runtime);
    }

    private static ZoneConfig zone(int zoneId, int nodeId, boolean using, boolean atRunTime) {
        ZoneResourceConfig unit = new ZoneResourceConfig(70, "zone_db_70", "cache_redis1", null, nodeId);
        ZoneConfig config = new ZoneConfig(zoneId, "s" + zoneId, 0, 70, new Date(T0),
                using, false, 0, 1000, 5000,
                new Date(0L), new Date(4_000_000_000_000L),
                atRunTime ? new Date(0L) : new Date(4_100_000_000_000L),
                new Date(4_200_000_000_000L),
                "", "", new Date(T0), Collections.<String>emptySet(), 0);
        unit.addZoneConfig(config);
        return config;
    }
}
