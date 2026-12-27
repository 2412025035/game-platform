package com.zyd.game.gameserver.zone.placement;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.After;
import org.junit.Test;

/**
 * {@link PlacementRuntime} 的五条口径：<b>成功替换、失败保留上一份、年龄按注入时钟算、
 * 只有 ACTIVE 的 owner 才算本机持有、启动/停止幂等</b>。
 *
 * <p><b>为什么「失败保留上一份」是硬要求</b>：控制面短暂不可用不等于「所有单元无主」。
 * 把失败折成空快照会让路由瞬间全部 {@code NO_ROUTE}，症状是「GM 踢人全报不在线」，
 * 而真正原因是查询失败 —— 方向会查错。
 */
public class PlacementRuntimeTest {

    private static final long T0 = 1_700_000_000_000L;

    private PlacementRuntime runtime;

    @After
    public void tearDown() {
        if (runtime != null) {
            runtime.stop();
            runtime = null;
        }
        PlacementRuntime.uninstall();
    }

    private static UnitPlacement unit(int unitId, int owner, PlacementState state) {
        return new UnitPlacement(unitId, owner, 1L, state, Long.MAX_VALUE);
    }

    private static UnitPlacement unit(int unitId, int owner, PlacementState state, long epoch) {
        return new UnitPlacement(unitId, owner, epoch, state, Long.MAX_VALUE);
    }

    private static PlacementSnapshot snapshot(long loadedAt, UnitPlacement... units) {
        Map<Integer, UnitPlacement> map = new java.util.LinkedHashMap<>();
        for (UnitPlacement unit : units) {
            map.put(Integer.valueOf(unit.unitId()), unit);
        }
        return new PlacementSnapshot(1L, loadedAt, "test", map);
    }

    private static PlacementSnapshot dynamicSnapshot(long loadedAt, UnitPlacement... units) {
        Map<Integer, UnitPlacement> map = new java.util.LinkedHashMap<>();
        for (UnitPlacement unit : units) {
            map.put(Integer.valueOf(unit.unitId()), unit);
        }
        return new PlacementSnapshot(1L, loadedAt, "resource-lease", true, map);
    }

    private static class FakeSource implements PlacementSource {

        private final AtomicReference<PlacementSnapshot> next = new AtomicReference<>();

        private volatile RuntimeException failure;

        private final AtomicLong loads = new AtomicLong();

        @Override
        public PlacementSnapshot load() {
            loads.incrementAndGet();
            if (failure != null) {
                throw failure;
            }
            PlacementSnapshot current = next.get();
            if (current == null) {
                throw new IllegalStateException("用例没有设置 next");
            }
            return current;
        }

        @Override
        public String name() {
            return "test";
        }
    }

    @Test
    public void refreshSuccessReplacesSnapshotAndCounts() {
        FakeSource source = new FakeSource();
        source.next.set(snapshot(T0, unit(70, 1, PlacementState.ACTIVE)));
        runtime = new PlacementRuntime(source, 60_000L, 1, () -> T0, (line, abnormal) -> { });

        runtime.refreshNow();

        assertEquals(Integer.valueOf(1), Integer.valueOf(runtime.snapshot().unitCount()));
        assertEquals(Long.valueOf(1L), runtime.stats().snapshot().get("refreshSuccess"));
        assertEquals(Long.valueOf(0L), runtime.stats().snapshot().get("refreshFailure"));
        assertTrue("成功刷新后不该留下错误", runtime.lastError().isEmpty());
    }

    @Test
    public void refreshFailureKeepsPreviousSnapshot() {
        FakeSource source = new FakeSource();
        source.next.set(snapshot(T0, unit(70, 1, PlacementState.ACTIVE)));
        runtime = new PlacementRuntime(source, 60_000L, 1, () -> T0, (line, abnormal) -> { });
        runtime.refreshNow();
        PlacementSnapshot previous = runtime.snapshot();

        source.failure = new IllegalStateException("control plane down");
        runtime.refreshNow();

        assertSame("失败必须保留上一份：折成空快照会让所有单元瞬间无主", previous, runtime.snapshot());
        assertEquals(Long.valueOf(1L), runtime.stats().snapshot().get("refreshFailure"));
        assertTrue("失败原因要可见：" + runtime.lastError(),
                runtime.lastError().contains("control plane down"));
    }

    @Test
    public void snapshotAgeUsesInjectedClock() {
        FakeSource source = new FakeSource();
        source.next.set(snapshot(T0, unit(70, 1, PlacementState.ACTIVE)));
        AtomicLong clock = new AtomicLong(T0);
        runtime = new PlacementRuntime(source, 60_000L, 1, clock::get, (line, abnormal) -> { });
        runtime.refreshNow();

        clock.set(T0 + 1_500L);
        assertEquals(1_500L, runtime.snapshotAgeMs());
    }

    @Test
    public void onlyActiveOwnerCountsAsLocalOwner() {
        FakeSource source = new FakeSource();
        source.next.set(snapshot(T0,
                unit(70, 1, PlacementState.ACTIVE),
                unit(71, 1, PlacementState.DRAINING),
                unit(72, 2, PlacementState.ACTIVE)));
        runtime = new PlacementRuntime(source, 60_000L, 1, () -> T0, (line, abnormal) -> { });
        runtime.refreshNow();

        assertTrue("ACTIVE 且 owner=本机：是持有者", runtime.isOwner(70));
        assertFalse("DRAINING 期间不再接新工作：不算持有者", runtime.isOwner(71));
        assertFalse("owner 是别的节点：不算持有者", runtime.isOwner(72));
        assertFalse("不存在的单元：不算持有者", runtime.isOwner(999));
    }

    @Test
    public void decisionOfCombinesStateAndOwnership() {
        FakeSource source = new FakeSource();
        source.next.set(snapshot(T0,
                unit(70, 1, PlacementState.ACTIVE),
                unit(71, 1, PlacementState.DRAINING),
                unit(72, 1, PlacementState.FLUSHED),
                unit(73, 2, PlacementState.ACTIVE),
                unit(74, 1, PlacementState.FENCED),
                unit(75, 0, PlacementState.UNKNOWN)));
        runtime = new PlacementRuntime(source, 60_000L, 1, () -> T0, (line, abnormal) -> { });
        runtime.refreshNow();

        assertEquals(PlacementDecision.ALLOW, runtime.decisionOf(70));
        assertEquals("排空中：拒绝新写/新登录，可等切主后重试",
                PlacementDecision.MIGRATING, runtime.decisionOf(71));
        assertEquals("已刷完、等 epoch：仍然拒绝新写",
                PlacementDecision.MIGRATING, runtime.decisionOf(72));
        assertEquals("归属在别的节点：拒绝，先改路由",
                PlacementDecision.NOT_OWNER, runtime.decisionOf(73));
        assertEquals("已失权：拒绝", PlacementDecision.NOT_OWNER, runtime.decisionOf(74));
        assertEquals("没有结论：按接入前行为放行", PlacementDecision.UNKNOWN, runtime.decisionOf(75));
        assertEquals("没有该单元：按接入前行为放行", PlacementDecision.UNKNOWN, runtime.decisionOf(999));
    }

    @Test
    public void dynamicModeMissingOrUnknownFailsClosed() {
        FakeSource source = new FakeSource();
        source.next.set(dynamicSnapshot(T0,
                unit(70, 1, PlacementState.ACTIVE),
                unit(75, 0, PlacementState.UNKNOWN),
                unit(76, 2, PlacementState.ACTIVE)));
        runtime = new PlacementRuntime(source, 60_000L, 1, () -> T0, (line, abnormal) -> { });
        runtime.refreshNow();

        assertEquals("动态模式：本机 ACTIVE 仍放行", PlacementDecision.ALLOW, runtime.decisionOf(70));
        assertEquals("动态模式下缺失归属必须 fail-closed，不能按 UNKNOWN 放行",
                PlacementDecision.NOT_OWNER, runtime.decisionOf(999));
        assertEquals("动态模式下 UNKNOWN 行必须 fail-closed",
                PlacementDecision.NOT_OWNER, runtime.decisionOf(75));
        assertEquals("动态模式下但不是本机 owner 同样拒绝",
                PlacementDecision.NOT_OWNER, runtime.decisionOf(76));
        PlacementRuntime unknownNode = new PlacementRuntime(source, 60_000L, 0, () -> T0,
                (line, abnormal) -> { });
        unknownNode.refreshNow();
        assertEquals("动态模式 + 未知本机节点（localNodeId=0）也拒绝",
                PlacementDecision.NOT_OWNER, unknownNode.decisionOf(70));
    }

    @Test
    public void localFenceBlocksWritesUntilSnapshotCatchesUp() {
        FakeSource source = new FakeSource();
        source.next.set(snapshot(T0, unit(70, 1, PlacementState.ACTIVE)));
        runtime = new PlacementRuntime(source, 60_000L, 1, () -> T0, (line, abnormal) -> { });
        runtime.refreshNow();
        assertEquals("交接前：本机持有，放行", PlacementDecision.ALLOW, runtime.decisionOf(70));

        // 交接完成：控制面已经把 owner 切走，但本地快照还是旧的（ACTIVE、owner=自己）。
        runtime.fenceLocally(70, 1, 1L);

        assertEquals("移交后、快照追上之前必须拒绝（否则旧快照会继续放行双写）",
                PlacementDecision.NOT_OWNER, runtime.decisionOf(70));
        assertFalse("isOwner 也要跟着变 false", runtime.isOwner(70));
        assertEquals(1, runtime.locallyFencedCount());

        // 同一份旧快照再刷一轮：owner 与代次都没变 → 自裁必须保持。
        runtime.refreshNow();
        assertEquals(PlacementDecision.NOT_OWNER, runtime.decisionOf(70));
    }

    @Test
    public void localFenceReleasesWhenSnapshotShowsNewOwner() {
        FakeSource source = new FakeSource();
        source.next.set(snapshot(T0, unit(70, 1, PlacementState.ACTIVE)));
        runtime = new PlacementRuntime(source, 60_000L, 1, () -> T0, (line, abnormal) -> { });
        runtime.refreshNow();
        runtime.fenceLocally(70, 1, 1L);

        // 控制面落库后的快照：owner 换成 2、epoch+1。
        source.next.set(snapshot(T0, unit(70, 2, PlacementState.ACTIVE)));
        runtime.refreshNow();

        assertEquals("归属已明确改变：自裁解除（结论由快照给出 = 非本机）",
                0, runtime.locallyFencedCount());
        assertEquals(PlacementDecision.NOT_OWNER, runtime.decisionOf(70));
    }

    @Test
    public void localFenceReleasesOnlyOnHigherEpochFromTheSameOwner() {
        FakeSource source = new FakeSource();
        source.next.set(snapshot(T0, unit(70, 1, PlacementState.ACTIVE)));
        runtime = new PlacementRuntime(source, 60_000L, 1, () -> T0, (line, abnormal) -> { });
        runtime.refreshNow();
        runtime.fenceLocally(70, 1, 1L);

        // 同一个 owner、同一个 epoch：这是旧快照，不能解除。
        runtime.refreshNow();
        assertEquals(PlacementDecision.NOT_OWNER, runtime.decisionOf(70));

        // 控制面真的把单元又交回本机：owner 不变但 epoch 更高。
        source.next.set(snapshot(T0, unit(70, 1, PlacementState.ACTIVE, 2L)));
        runtime.refreshNow();
        assertEquals("同一 owner 的更高代次才算「确实交回本机」", 0, runtime.locallyFencedCount());
        assertEquals(PlacementDecision.ALLOW, runtime.decisionOf(70));
    }

    @Test
    public void localFenceStaysWhenNextSnapshotMissesTheUnit() {
        FakeSource source = new FakeSource();
        source.next.set(snapshot(T0, unit(70, 1, PlacementState.ACTIVE)));
        runtime = new PlacementRuntime(source, 60_000L, 1, () -> T0, (line, abnormal) -> { });
        runtime.refreshNow();
        runtime.fenceLocally(70, 1, 1L);

        // 新快照缺该单元记录：不能当成「归属已明确改变」，否则旧主会因 UNKNOWN 被写闸放行。
        source.next.set(snapshot(T0, unit(71, 1, PlacementState.ACTIVE)));
        runtime.refreshNow();

        assertEquals(1, runtime.locallyFencedCount());
        assertEquals("缺行保持自裁：拒绝，等快照给出明确归属结论",
                PlacementDecision.NOT_OWNER, runtime.decisionOf(70));
    }

    @Test
    public void startAndStopAreIdempotent() throws Exception {
        CountDownLatch loaded = new CountDownLatch(1);
        FakeSource source = new FakeSource() {
            @Override
            public PlacementSnapshot load() {
                PlacementSnapshot snapshot = super.load();
                loaded.countDown();
                return snapshot;
            }
        };
        source.next.set(snapshot(T0, unit(70, 1, PlacementState.ACTIVE)));
        runtime = new PlacementRuntime(source, 10L, 1, () -> T0, (line, abnormal) -> { });

        runtime.start();
        runtime.start();
        assertTrue("启动会先同步加载一轮", loaded.await(2, TimeUnit.SECONDS));
        runtime.stop();
        runtime.stop();

        assertTrue("成功加载至少一次", runtime.stats().snapshot().get("refreshSuccess") >= 1L);
    }

    @Test
    public void installRejectsDuplicateAndUninstallIsIdempotent() {
        FakeSource source = new FakeSource();
        source.next.set(snapshot(T0, unit(70, 1, PlacementState.ACTIVE)));
        runtime = new PlacementRuntime(source, 60_000L, 1, () -> T0, (line, abnormal) -> { });

        PlacementRuntime.install(runtime);
        try {
            PlacementRuntime.install(runtime);
            fail("归属快照是进程级单例：重复安装说明有人绕过了生命周期");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("已经安装过"));
        } finally {
            PlacementRuntime.uninstall();
        }
        PlacementRuntime.uninstall();
    }
}
