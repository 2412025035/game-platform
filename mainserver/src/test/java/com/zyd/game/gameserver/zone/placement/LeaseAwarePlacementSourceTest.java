package com.zyd.game.gameserver.zone.placement;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.sql.SQLException;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.Test;

import com.zyd.game.gameserver.zone.config.NodeDirectory;
import com.zyd.game.gameserver.zone.config.ZoneConfig;
import com.zyd.game.gameserver.zone.config.ZoneUnitConfig;
import com.zyd.game.gameserver.zone.config.ZoneTopologySnapshot;
import com.zyd.game.jdbc.DataAccessException;

/**
 * {@link LeaseAwarePlacementSource} 的四条口径：<b>租约行覆盖静态归属、没有租约行回落
 * {@code ZoneUnit.NodeId}、表不存在也回落、其它读失败要抛</b>。
 *
 * <p><b>为什么「表不存在」与「库连不上」必须分开</b>：前者是「还没接入」的正常状态，
 * 回落静态归属即可；后者是故障，折成静态会让观测看不到问题，而路由会继续用一份可能过期的归属。
 */
public class LeaseAwarePlacementSourceTest {

    private static final long T0 = 1_700_000_000_000L;

    private static final class FakeReader implements PlacementLeaseReader {

        private Map<Integer, LeaseRow> rows = Map.of();

        private RuntimeException failure;

        @Override
        public Map<Integer, LeaseRow> loadAll() {
            if (failure != null) {
                throw failure;
            }
            return rows;
        }
    }

    private static ZoneConfig zoneIn(int zoneId, int unitId, int nodeId) {
        ZoneUnitConfig unit = new ZoneUnitConfig(unitId, "zone_db_" + unitId, "cache_redis1", null, nodeId);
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

    private static LeaseAwarePlacementSource source(FakeReader reader) {
        return new LeaseAwarePlacementSource(LeaseAwarePlacementSourceTest::topology, reader, () -> T0);
    }

    @Test
    public void leaseRowsOverrideStaticOwnership() {
        FakeReader reader = new FakeReader();
        Map<Integer, PlacementLeaseReader.LeaseRow> rows = new LinkedHashMap<>();
        rows.put(Integer.valueOf(70), new PlacementLeaseReader.LeaseRow(
                70, 1, 5L, PlacementState.DRAINING, T0 + 5_000L));
        rows.put(Integer.valueOf(72), new PlacementLeaseReader.LeaseRow(
                72, 3, 2L, PlacementState.ACTIVE, Long.MAX_VALUE));
        reader.rows = rows;

        PlacementSnapshot snapshot = source(reader).load();

        assertEquals("resource-lease", snapshot.source());
        assertTrue("有租约行 = 控制面已接管归属，进入动态模式（缺失归属 fail-closed）", snapshot.dynamicMode());
        assertEquals("运行期租约没有全局版本：0 表示未接入控制面版本", 0L, snapshot.version());
        assertEquals(3, snapshot.unitCount());

        UnitPlacement unit70 = snapshot.placementOf(70).orElseThrow();
        assertEquals("租约行覆盖 ZoneUnit.NodeId=2", 1, unit70.ownerNodeId());
        assertEquals(5L, unit70.ownerEpoch());
        assertEquals(PlacementState.DRAINING, unit70.state());
        assertEquals(T0 + 5_000L, unit70.leaseExpireAtMs());

        UnitPlacement unit71 = snapshot.placementOf(71).orElseThrow();
        assertEquals("没有租约行且静态 NodeId=0：按无主处理", PlacementState.UNKNOWN, unit71.state());

        UnitPlacement unit72 = snapshot.placementOf(72).orElseThrow();
        assertEquals(3, unit72.ownerNodeId());
        assertEquals(2L, unit72.ownerEpoch());
        assertEquals(PlacementState.ACTIVE, unit72.state());
    }

    @Test
    public void missingTableFallsBackToStaticOwnership() {
        FakeReader reader = new FakeReader();
        reader.failure = new IllegalStateException("executeQuery 失败",
                new SQLException("Table 'resource.game_unit_lease' doesn't exist", "42S02"));

        PlacementSnapshot snapshot = source(reader).load();

        assertFalse("表还没建：仍是静态模式（UNKNOWN 放行，可回滚到 M0）", snapshot.dynamicMode());
        UnitPlacement unit70 = snapshot.placementOf(70).orElseThrow();
        assertEquals("表还没建：按 ZoneUnit.NodeId 静态归属", 2, unit70.ownerNodeId());
        assertEquals(PlacementState.ACTIVE, unit70.state());
        assertEquals(1L, unit70.ownerEpoch());
    }

    @Test
    public void emptyLeaseTableStaysStaticMode() {
        FakeReader reader = new FakeReader();
        reader.rows = Map.of();

        PlacementSnapshot snapshot = source(reader).load();

        assertFalse("表存在但零行：控制面尚未导入静态归属，按静态模式运行", snapshot.dynamicMode());
        assertEquals(2, snapshot.placementOf(70).orElseThrow().ownerNodeId());
        assertEquals(PlacementState.ACTIVE, snapshot.placementOf(70).orElseThrow().state());
    }

    @Test
    public void otherReadFailuresPropagate() {
        FakeReader reader = new FakeReader();
        reader.failure = new IllegalStateException("connection refused");

        try {
            source(reader).load();
            fail("库连不上不能折成静态归属：那会让观测看不到故障");
        } catch (RuntimeException expected) {
            assertTrue(expected.getMessage().contains("connection refused"));
        }
    }

    @Test
    public void leaseRowWithZeroOwnerBecomesUnknown() {
        FakeReader reader = new FakeReader();
        reader.rows = Map.of(Integer.valueOf(70), new PlacementLeaseReader.LeaseRow(
                70, 0, 3L, PlacementState.ACTIVE, Long.MAX_VALUE));

        UnitPlacement unit70 = source(reader).load().placementOf(70).orElseThrow();

        assertEquals("坏行防御：无主不能带 ACTIVE", PlacementState.UNKNOWN, unit70.state());
        assertEquals(0, unit70.ownerNodeId());
    }

    @Test
    public void missingTableDetectionWalksTheCauseChain() {
        assertTrue(LeaseAwarePlacementSource.isMissingTable(
                new IllegalStateException("x", new SQLException("doesn't exist", "42S02"))));
        assertTrue(LeaseAwarePlacementSource.isMissingTable(
                new IllegalStateException("x", new SQLException("Unknown table 'game_unit_lease'"))));
        assertTrue(LeaseAwarePlacementSource.isMissingTable(
                new DataAccessException("x", "SELECT 1", "42S02", 1146, null)));
        assertFalse(LeaseAwarePlacementSource.isMissingTable(
                new IllegalStateException("connection refused")));
    }
}
