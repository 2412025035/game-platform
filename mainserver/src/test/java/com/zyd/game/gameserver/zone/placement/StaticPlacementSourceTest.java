package com.zyd.game.gameserver.zone.placement;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Map;

import org.junit.Test;

import com.zyd.game.gameserver.zone.config.NodeDirectory;
import com.zyd.game.gameserver.zone.config.ZoneConfig;
import com.zyd.game.gameserver.zone.config.ZoneResourceConfig;
import com.zyd.game.gameserver.zone.config.ZoneTopologySnapshot;

/**
 * {@link StaticPlacementSource} 的三条口径：<b>从 {@code ZoneResource.NodeId} 读出归属、
 * {@code NodeId=0} 标成 UNKNOWN、拓扑为 null 时给空快照</b>。
 *
 * <p><b>为什么 {@code NodeId=0} 不能标成 ACTIVE</b>：0 是「还没回填」，不是真实节点。
 * 标成 ACTIVE 会让路由/观测以为「有主但地址是 0」，比「无主」更难查。
 */
public class StaticPlacementSourceTest {

    private static final long T0 = 1_700_000_000_000L;

    private static ZoneConfig zoneIn(int zoneId, int unitId, int nodeId) {
        ZoneResourceConfig unit = new ZoneResourceConfig(unitId, "zone_db_" + unitId, "cache_redis1", null, nodeId);
        ZoneConfig zone = new ZoneConfig(zoneId, "s" + zoneId, 0, unitId, new Date(T0), true, false,
                0, 1000, 5000, new Date(0L), new Date(4_000_000_000_000L),
                new Date(0L), new Date(4_000_000_000_000L),
                "", "", new Date(T0), Collections.<String>emptySet(), 0);
        unit.addZoneConfig(zone);
        return zone;
    }

    private static ZoneTopologySnapshot topology() {
        return ZoneTopologySnapshot.of(
                Arrays.asList(zoneIn(7, 70, 2), zoneIn(8, 71, 0), zoneIn(9, 72, 3)),
                null, null, NodeDirectory.empty(),
                Map.of(Integer.valueOf(7), Integer.valueOf(70),
                        Integer.valueOf(8), Integer.valueOf(71),
                        Integer.valueOf(9), Integer.valueOf(72)),
                Map.of(Integer.valueOf(70), Integer.valueOf(2),
                        Integer.valueOf(71), Integer.valueOf(0),
                        Integer.valueOf(72), Integer.valueOf(3)));
    }

    @Test
    public void readsOwnersFromTopology() {
        StaticPlacementSource source = new StaticPlacementSource(StaticPlacementSourceTest::topology, () -> T0);

        PlacementSnapshot snapshot = source.load();

        assertEquals("静态来源没有控制面版本", 0L, snapshot.version());
        assertEquals("static", snapshot.source());
        assertEquals(T0, snapshot.loadedAtMs());
        assertEquals(3, snapshot.unitCount());

        UnitPlacement unit70 = snapshot.placementOf(70).orElseThrow();
        assertEquals(2, unit70.ownerNodeId());
        assertEquals(1L, unit70.ownerEpoch());
        assertEquals(PlacementState.ACTIVE, unit70.state());
        assertEquals("静态归属不设租约", Long.MAX_VALUE, unit70.leaseExpireAtMs());

        UnitPlacement unit72 = snapshot.placementOf(72).orElseThrow();
        assertEquals(3, unit72.ownerNodeId());
        assertEquals(PlacementState.ACTIVE, unit72.state());
    }

    @Test
    public void nodeIdZeroBecomesUnknown() {
        StaticPlacementSource source = new StaticPlacementSource(StaticPlacementSourceTest::topology, () -> T0);

        UnitPlacement unit71 = source.load().placementOf(71).orElseThrow();

        assertEquals("0 = 还没回填，不是真实节点", 0, unit71.ownerNodeId());
        assertEquals(PlacementState.UNKNOWN, unit71.state());
        assertTrue("无主不能被路由到", !unit71.isRoutable());
    }

    @Test
    public void nullTopologyIsEmptySnapshot() {
        StaticPlacementSource source = new StaticPlacementSource(() -> null, () -> T0);

        PlacementSnapshot snapshot = source.load();

        assertEquals(0, snapshot.unitCount());
        assertEquals("static", snapshot.source());
        assertEquals(T0, snapshot.loadedAtMs());
    }
}
