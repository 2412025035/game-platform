package com.zyd.game.gameserver.zone.placement;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.Test;

/**
 * {@link DrainCoordinator} 的口径：<b>先踢人再刷库再上报、超时不上报、刷库失败不上报、
 * FENCED 只踢人不刷库、归属变化要触发区服重载、交接只在 FLUSHED 之后且失败路径不交接</b>。
 *
 * <p><b>为什么「超时不上报」是硬要求</b>：上报 {@code FLUSHED} 等于告诉控制面「可以切了」；
 * 旧主还有活会话时切走，就是两个进程同时写同一个用户。宁可让运维看到超时后决定强切，
 * 也不能让协调器自己把双写窗口打开。
 */
public class DrainCoordinatorTest {

    private static final long T0 = 1_700_000_000_000L;

    private static final int LOCAL = 1;

    private static final class FakeView implements DrainCoordinator.UnitView {

        private final AtomicInteger online;

        private final boolean evictWorks;

        private int evictions;

        private FakeView(int online, boolean evictWorks) {
            this.online = new AtomicInteger(online);
            this.evictWorks = evictWorks;
        }

        @Override
        public int onlineUsers() {
            return online.get();
        }

        @Override
        public void evictAll(String prompt) {
            evictions++;
            if (evictWorks) {
                online.set(0);
            }
        }
    }

    private static final class Fixture {

        private final Map<Integer, FakeView> views = new HashMap<>();

        private final List<String> events = new ArrayList<>();

        private final AtomicInteger flushCalls = new AtomicInteger();

        private final List<String> flushed = new ArrayList<>();

        /** 关键动作的<b>发生顺序</b>：用来断言「交接只在刷库 + 上报之后」。 */
        private final List<String> sequence = new ArrayList<>();

        private final List<Integer> flushedUnitIds = new ArrayList<>();

        private final List<Integer> handedOver = new ArrayList<>();

        /** 本地自裁的记录：{@code unitId:owner:epoch}。 */
        private final List<String> locallyFenced = new ArrayList<>();

        private RuntimeException flushFailure;

        private boolean markFlushedResult = true;

        private final PlacementStats stats = new PlacementStats();

        private final DrainCoordinator coordinator;

        private Fixture(long timeoutMs) {
            DrainCoordinator.UnitViews unitViews = unitId -> views.get(Integer.valueOf(unitId));
            DrainCoordinator.FlushAction flush = unitId -> {
                flushCalls.incrementAndGet();
                flushedUnitIds.add(Integer.valueOf(unitId));
                sequence.add("flush:" + unitId);
                if (flushFailure != null) {
                    throw flushFailure;
                }
            };
            PlacementLeaseWriter writer = (unitId, epoch) -> {
                flushed.add(unitId + ":" + epoch);
                if (markFlushedResult) {
                    sequence.add("markFlushed");
                }
                return markFlushedResult;
            };
            DrainCoordinator.HandoverAction handover = unitId -> {
                sequence.add("handover");
                handedOver.add(Integer.valueOf(unitId));
            };
            DrainCoordinator.LocalFenceAction localFence = (unitId, ownerNodeId, ownerEpoch) -> {
                sequence.add("localFence");
                locallyFenced.add(unitId + ":" + ownerNodeId + ":" + ownerEpoch);
            };
            coordinator = new DrainCoordinator(LOCAL, unitViews, flush, writer, stats,
                    new DrainCoordinator.Config(timeoutMs, "migrating"), () -> T0,
                    (warning, message) -> events.add((warning ? "WARN " : "INFO ") + message), handover,
                    localFence);
        }

        Fixture view(int unitId, int online, boolean evictWorks) {
            views.put(Integer.valueOf(unitId), new FakeView(online, evictWorks));
            return this;
        }
    }

    private static PlacementSnapshot snapshot(UnitPlacement... units) {
        Map<Integer, UnitPlacement> map = new LinkedHashMap<>();
        for (UnitPlacement unit : units) {
            map.put(Integer.valueOf(unit.unitId()), unit);
        }
        return new PlacementSnapshot(1L, T0, "test", map);
    }

    private static UnitPlacement unit(int unitId, int owner, long epoch, PlacementState state) {
        return new UnitPlacement(unitId, owner, epoch, state, Long.MAX_VALUE);
    }

    @Test
    public void drainingEvictsThenFlushesAndReports() {
        Fixture fixture = new Fixture(10_000L).view(70, 3, true);

        assertTrue("第一次看到本机持有的单元：应触发一次区服重载",
                fixture.coordinator.tick(snapshot(unit(70, LOCAL, 1, PlacementState.ACTIVE)), T0));
        assertFalse("同一份归属：不重复触发重载",
                fixture.coordinator.tick(snapshot(unit(70, LOCAL, 1, PlacementState.ACTIVE)), T0));

        fixture.coordinator.tick(snapshot(unit(70, LOCAL, 5, PlacementState.DRAINING)), T0);
        assertEquals("DRAINING 第一步是踢人", 1, fixture.views.get(70).evictions);
        assertEquals("还没走完，不能刷库/上报", 0, fixture.flushCalls.get());
        assertTrue(fixture.flushed.isEmpty());

        fixture.coordinator.tick(snapshot(unit(70, LOCAL, 5, PlacementState.DRAINING)), T0 + 1);
        assertEquals("人走完后刷一次库", 1, fixture.flushCalls.get());
        assertEquals("刷库必须带目标单元 id（按单元排空）", List.of(70), fixture.flushedUnitIds);
        assertEquals(List.of("70:5"), fixture.flushed);
        assertEquals(DrainCoordinator.Phase.FLUSHED, fixture.coordinator.phases().get(70));
        assertEquals(Long.valueOf(1L), fixture.stats.snapshot().get("drainStarted"));
        assertEquals(Long.valueOf(1L), fixture.stats.snapshot().get("drainFlushed"));
        assertEquals(Long.valueOf(3L), fixture.stats.snapshot().get("evictedUsers"));
    }

    @Test
    public void flushIsScopedToDrainingUnitsOnly() {
        Fixture fixture = new Fixture(10_000L).view(70, 0, true).view(71, 0, true).view(85, 0, true);

        PlacementSnapshot snapshot = snapshot(
                unit(70, LOCAL, 5, PlacementState.DRAINING),
                unit(71, LOCAL, 6, PlacementState.DRAINING),
                unit(85, LOCAL, 1, PlacementState.ACTIVE));
        fixture.coordinator.tick(snapshot, T0);
        // 首 tick 只踢人/建状态；在线为 0 时下一 tick 才刷库并上报。
        fixture.coordinator.tick(snapshot, T0 + 1);

        assertEquals("只刷正在排空的单元，且每个排空单元拿到自己的 unitId",
                List.of(70, 71), fixture.flushedUnitIds);
        assertEquals(List.of("70:5", "71:6"), fixture.flushed);
        assertTrue("刷库必须在 markFlushed 之前",
                fixture.sequence.indexOf("flush:70") < fixture.sequence.indexOf("markFlushed"));
    }

    @Test
    public void timeoutDoesNotReportFlushed() {
        Fixture fixture = new Fixture(1_000L).view(70, 3, false);

        fixture.coordinator.tick(snapshot(unit(70, LOCAL, 5, PlacementState.DRAINING)), T0);
        fixture.coordinator.tick(snapshot(unit(70, LOCAL, 5, PlacementState.DRAINING)), T0 + 1_001);

        assertEquals(DrainCoordinator.Phase.FAILED, fixture.coordinator.phases().get(70));
        assertEquals("超时不能刷库/上报", 0, fixture.flushCalls.get());
        assertTrue("超时不能报 FLUSHED", fixture.flushed.isEmpty());
        assertEquals(Long.valueOf(1L), fixture.stats.snapshot().get("drainTimedOut"));
        assertEquals(Long.valueOf(1L), fixture.stats.snapshot().get("drainFailed"));
    }

    @Test
    public void flushFailureDoesNotReportFlushed() {
        Fixture fixture = new Fixture(10_000L).view(70, 0, true);
        fixture.flushFailure = new IllegalStateException("db down");

        fixture.coordinator.tick(snapshot(unit(70, LOCAL, 5, PlacementState.DRAINING)), T0);
        fixture.coordinator.tick(snapshot(unit(70, LOCAL, 5, PlacementState.DRAINING)), T0 + 1);

        assertEquals(DrainCoordinator.Phase.FAILED, fixture.coordinator.phases().get(70));
        assertTrue("刷库失败不能报 FLUSHED", fixture.flushed.isEmpty());
        assertEquals(Long.valueOf(1L), fixture.stats.snapshot().get("drainFailed"));
    }

    @Test
    public void markFlushedZeroRowsDoesNotPretendSuccess() {
        Fixture fixture = new Fixture(10_000L).view(70, 0, true);
        fixture.markFlushedResult = false;

        fixture.coordinator.tick(snapshot(unit(70, LOCAL, 5, PlacementState.DRAINING)), T0);
        fixture.coordinator.tick(snapshot(unit(70, LOCAL, 5, PlacementState.DRAINING)), T0 + 1);

        assertEquals(DrainCoordinator.Phase.FAILED, fixture.coordinator.phases().get(70));
        assertEquals(Long.valueOf(1L), fixture.stats.snapshot().get("drainFailed"));
    }

    @Test
    public void fencedEvictsButDoesNotFlush() {
        Fixture fixture = new Fixture(10_000L).view(70, 2, true);

        fixture.coordinator.tick(snapshot(unit(70, LOCAL, 6, PlacementState.FENCED)), T0);

        assertEquals("FENCED 要踢人", 1, fixture.views.get(70).evictions);
        assertEquals("FENCED 不刷库（新主接管）", 0, fixture.flushCalls.get());
        assertTrue(fixture.flushed.isEmpty());
        assertEquals(DrainCoordinator.Phase.FENCED, fixture.coordinator.phases().get(70));
        assertEquals(Long.valueOf(1L), fixture.stats.snapshot().get("drainFenced"));
    }

    @Test
    public void ownershipChangeSuggestsZoneReload() {
        Fixture fixture = new Fixture(10_000L).view(70, 0, true);

        assertTrue(fixture.coordinator.tick(snapshot(unit(70, LOCAL, 1, PlacementState.ACTIVE)), T0));
        assertFalse(fixture.coordinator.tick(snapshot(unit(70, LOCAL, 1, PlacementState.ACTIVE)), T0));
        assertTrue("归属切到别的节点：本机要卸载该单元",
                fixture.coordinator.tick(snapshot(unit(70, 2, 2, PlacementState.ACTIVE)), T0));
    }

    @Test
    public void notLoadedUnitCanReportFlushedWithoutFlush() {
        Fixture fixture = new Fixture(10_000L); // 没有 view：单元不在本机加载

        fixture.coordinator.tick(snapshot(unit(70, LOCAL, 5, PlacementState.DRAINING)), T0);

        assertEquals("没有在线用户/内存态：不需要刷库", 0, fixture.flushCalls.get());
        assertEquals(List.of("70:5"), fixture.flushed);
        assertEquals(DrainCoordinator.Phase.FLUSHED, fixture.coordinator.phases().get(70));
    }

    /**
     * 交接（关本地资源 + {@code closeScope}）必须发生在「刷库 + 上报 FLUSHED」<b>之后</b>。
     *
     * <p><b>为什么只看顺序不看次数</b>：交接本身很简单，顺序错了才是灾难 —— actor 先被关掉，
     * 刷库就再也拿不到内存态，等于把在线用户的状态直接扔掉（而且不会报错）。
     * 所以这里把 flush / markFlushed / handover 三个动作记进同一条时间线再逐字断言。
     */
    @Test
    public void handoverRunsOnlyAfterFlushed() {
        Fixture fixture = new Fixture(10_000L).view(70, 2, true);

        fixture.coordinator.tick(snapshot(unit(70, LOCAL, 5, PlacementState.DRAINING)), T0);
        assertTrue("踢人阶段不能交接（人还没走完，刷库只能拿到半截状态）", fixture.handedOver.isEmpty());

        fixture.coordinator.tick(snapshot(unit(70, LOCAL, 5, PlacementState.DRAINING)), T0 + 1);
        assertEquals("刷库并上报 FLUSHED 之后必须交接一次", List.of(Integer.valueOf(70)), fixture.handedOver);
        assertEquals("顺序铁律：flush → markFlushed → handover → localFence",
                List.of("flush:70", "markFlushed", "handover", "localFence"), fixture.sequence);
        assertEquals("交接后立刻本地自裁（不等快照刷新）", List.of("70:1:5"), fixture.locallyFenced);
    }

    /**
     * 没走到 FLUSHED 就<b>不</b>本地自裁：自裁了却不交接，单元还归本机，写闸会一直拒绝到自己接回来。
     */
    @Test
    public void localFenceSkippedWhenFlushDidNotSucceed() {
        Fixture timedOut = new Fixture(1_000L).view(70, 3, false);
        timedOut.coordinator.tick(snapshot(unit(70, LOCAL, 5, PlacementState.DRAINING)), T0);
        timedOut.coordinator.tick(snapshot(unit(70, LOCAL, 5, PlacementState.DRAINING)), T0 + 1_001);
        assertTrue("排空超时不能自裁（单元还归本机）", timedOut.locallyFenced.isEmpty());

        Fixture flushFailed = new Fixture(10_000L).view(71, 0, true);
        flushFailed.flushFailure = new IllegalStateException("db down");
        flushFailed.coordinator.tick(snapshot(unit(71, LOCAL, 5, PlacementState.DRAINING)), T0);
        flushFailed.coordinator.tick(snapshot(unit(71, LOCAL, 5, PlacementState.DRAINING)), T0 + 1);
        assertTrue("刷库失败不能自裁", flushFailed.locallyFenced.isEmpty());
    }

    /**
     * 没真的记到 FLUSHED 就<b>不许</b>交接：排空超时、刷库抛异常、上报影响 0 行 三条路径都不交接。
     *
     * <p>反过来（失败也照样交接）会制造最难查的一种事故：控制面看到 FAILED 不切主，
     * 本地 actor 却已经被关掉 —— 用户还在线，他的 actor 没了。
     *
     * <p><b>2026-12-13 严格化</b>：原先「上报影响 0 行」被当作例外允许交接（理由是代次已被别人改掉、
     * 本地关资源属幂等清理）。现在改成严格口径 —— {@code reportFlushed} 返回 {@code false} 就到此为止，
     * 交接与本地自裁都不做。理由：没记到 FLUSHED 说明本机这一轮的事实已经过期，
     * 「照旧关资源」会让本机的动作与库里的真相错位；代次是别人的，收尾也该由别人做。
     */
    @Test
    public void handoverSkippedWhenFlushDidNotSucceed() {
        Fixture timedOut = new Fixture(1_000L).view(70, 3, false);
        timedOut.coordinator.tick(snapshot(unit(70, LOCAL, 5, PlacementState.DRAINING)), T0);
        timedOut.coordinator.tick(snapshot(unit(70, LOCAL, 5, PlacementState.DRAINING)), T0 + 1_001);
        assertEquals(DrainCoordinator.Phase.FAILED, timedOut.coordinator.phases().get(70));
        assertTrue("排空超时不能交接（旧主还有活会话）", timedOut.handedOver.isEmpty());

        Fixture flushFailed = new Fixture(10_000L).view(71, 0, true);
        flushFailed.flushFailure = new IllegalStateException("db down");
        flushFailed.coordinator.tick(snapshot(unit(71, LOCAL, 5, PlacementState.DRAINING)), T0);
        flushFailed.coordinator.tick(snapshot(unit(71, LOCAL, 5, PlacementState.DRAINING)), T0 + 1);
        assertEquals(DrainCoordinator.Phase.FAILED, flushFailed.coordinator.phases().get(71));
        assertTrue("刷库失败不能交接（此时关 actor 会丢内存态）", flushFailed.handedOver.isEmpty());

        Fixture zeroRows = new Fixture(10_000L).view(72, 0, true);
        zeroRows.markFlushedResult = false;
        zeroRows.coordinator.tick(snapshot(unit(72, LOCAL, 5, PlacementState.DRAINING)), T0);
        zeroRows.coordinator.tick(snapshot(unit(72, LOCAL, 5, PlacementState.DRAINING)), T0 + 1);
        assertEquals("上报影响 0 行不是 FLUSHED", DrainCoordinator.Phase.FAILED,
                zeroRows.coordinator.phases().get(72));
        assertTrue("0 行（代次已被别人改掉）必须不交接：本机这一轮的事实已过期", zeroRows.handedOver.isEmpty());
        assertTrue("0 行也不做本地自裁", zeroRows.locallyFenced.isEmpty());
    }
}
