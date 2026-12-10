package com.zyd.game.gameserver.zone.placement;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.Test;

/**
 * {@link PlacementReport} 的可读性守卫：<b>状态计数稳定、在线数没有时显示 n/a、
 * 年龄未加载时显示 n/a、失败原因可见</b>。
 *
 * <p><b>为什么格式也值得测</b>：这份输出同时给 GM 工具与周期日志用。字段名/顺序漂移不会让
 * 任何功能失败，但会让「两次输出无法对比」—— 运维只能凭记忆读，正是观测最容易失效的地方。
 */
public class PlacementReportTest {

    private static final long T0 = 1_700_000_000_000L;

    private static PlacementSnapshot snapshot(UnitPlacement... units) {
        Map<Integer, UnitPlacement> map = new LinkedHashMap<>();
        for (UnitPlacement unit : units) {
            map.put(Integer.valueOf(unit.unitId()), unit);
        }
        return new PlacementSnapshot(3L, T0, "test", map);
    }

    @Test
    public void reportShowsStatesLeasesAndCounters() {
        PlacementStats stats = new PlacementStats();
        stats.markRefreshSuccess();
        stats.markRoutedToPlacement();
        stats.markDeniedNotOwner();
        PlacementSnapshot snapshot = snapshot(
                new UnitPlacement(70, 1, 2L, PlacementState.ACTIVE, Long.MAX_VALUE),
                new UnitPlacement(71, 2, 3L, PlacementState.DRAINING, T0 + 5_000L),
                new UnitPlacement(72, 0, 0L, PlacementState.FENCED, 0L));

        String report = PlacementReport.describe(snapshot, stats, 1, T0 + 1_000L, 500L, "",
                unitId -> unitId == 70 ? Integer.valueOf(12) : null, "test");

        assertTrue("状态计数必须五项齐全且顺序固定：" + report,
                report.contains("placement.states:ACTIVE=1,DRAINING=1,FLUSHED=0,FENCED=1,UNKNOWN=0"));
        assertTrue("本机持有 + 在线数可见：" + report,
                report.contains("unit.70:owner=1 epoch=2 state=ACTIVE leaseRemainingMs=-1 onlineUsers=12 local=true"));
        assertTrue("排空中的租约剩余要算出来，非本机单元在线数只能是 n/a：" + report,
                report.contains("unit.71:owner=2 epoch=3 state=DRAINING leaseRemainingMs=4000 onlineUsers=n/a local=false"));
        assertTrue("已失权/无主：" + report,
                report.contains("unit.72:owner=0 epoch=0 state=FENCED leaseRemainingMs=0 onlineUsers=n/a local=false"));
        assertTrue("计数要原样出现：" + report, report.contains("placement.deniedNotOwner:1"));
        assertTrue("年龄要原样出现：" + report, report.contains("placement.ageMs:500"));
    }

    @Test
    public void unloadedAgeAndLastErrorAreVisible() {
        PlacementStats stats = new PlacementStats();
        PlacementSnapshot snapshot = snapshot();

        String report = PlacementReport.describe(snapshot, stats, 0, T0, -1L,
                "IllegalStateException: control plane down", unitId -> null, "test");

        assertTrue("还没成功加载过：年龄必须显示 n/a，不能显示 0：" + report,
                report.contains("placement.ageMs:n/a"));
        assertTrue("失败原因必须可见：" + report,
                report.contains("placement.lastError:IllegalStateException: control plane down"));
        assertTrue("没有单元时 unitCount=0：" + report, report.contains("placement.unitCount:0"));
    }

    @Test
    public void summaryListsOnlyAbnormalUnits() {
        PlacementSnapshot snapshot = snapshot(
                new UnitPlacement(70, 1, 1L, PlacementState.ACTIVE, Long.MAX_VALUE),
                new UnitPlacement(71, 2, 2L, PlacementState.DRAINING, T0 + 5_000L),
                new UnitPlacement(72, 0, 0L, PlacementState.FENCED, 0L));

        String report = PlacementReport.summary(snapshot, new PlacementStats(), 1, T0 + 1_000L, 0L, "", "test");

        assertTrue("排空中的单元必须出现在周期日志里：" + report, report.contains("unit.71:"));
        assertTrue("已失权的单元必须出现在周期日志里：" + report, report.contains("unit.72:"));
        assertFalse("正常 ACTIVE 单元不该淹没日志：" + report, report.contains("unit.70:"));
        assertTrue("异常计数是「扫过且没有异常」的证据：" + report, report.contains("unit.abnormal:2"));
    }
}
