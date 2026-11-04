package com.zyd.game.misc.warzone.sync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.Before;
import org.junit.Test;

import com.zyd.game.misc.warzone.WarZoneNotPublishedException;
import com.zyd.game.misc.warzone.WarZoneSnapshot;

/**
 * 本地缓存的三条不变量（版本单调 / 摘要自洽 / 同版本不覆盖）与就绪判定。
 *
 * <p>每条断言都对应任务书 §8.5 的一句话，而不是「这个类有哪些方法」——
 * 删掉任何一条守卫，下面都会有 1 条用例变红（敏感性见 results 的 sensitivity 记录）。
 */
public class WarZoneNodeCacheTest {

    private static final long DAY = SyncFixtures.DAY;
    private static final long BASIS = SyncFixtures.BASIS;
    private static final String PURPOSE = SyncFixtures.PURPOSE;
    private static final List<List<Integer>> GROUPS_A = List.of(List.of(1, 2), List.of(3, 4));
    private static final List<List<Integer>> GROUPS_B = List.of(List.of(1), List.of(2, 3, 4));

    private WarZoneNodeCache cache;

    @Before
    public void setUp() {
        cache = new WarZoneNodeCache();
    }

    @Test
    public void shouldAnswerTheVersionEffectiveAtTheMoment() {
        WarZoneSnapshot v1 = SyncFixtures.snapshot("2026-11-03", 1L, BASIS, -1L, GROUPS_A);
        assertTrue(cache.apply(v1));

        Readiness readiness = cache.readiness(PURPOSE, BASIS + DAY);
        assertEquals(Readiness.Status.READY, readiness.status());
        assertEquals(1L, readiness.effectiveVersion());
        assertEquals(1L, readiness.latestVersion());
        assertEquals("READY 时不该有原因文本", "", readiness.reason());
        assertSame("返回的必须是同一份不可变快照，不是副本", v1,
                cache.snapshotFor(PURPOSE, BASIS + DAY));
    }

    @Test
    public void futureVersionShouldBeStoredAndReportedAsPreloaded() {
        WarZoneSnapshot v1 = SyncFixtures.snapshot("2026-11-03", 1L, BASIS, BASIS + DAY, GROUPS_A);
        WarZoneSnapshot v2 = SyncFixtures.snapshot("2026-11-04", 2L, BASIS + DAY, -1L, GROUPS_B);
        cache.apply(v1);
        assertTrue("未来版本必须能提前收下（§8.5 预加载）", cache.apply(v2));

        Readiness before = cache.readiness(PURPOSE, BASIS + DAY / 2);
        assertEquals(Readiness.Status.READY, before.status());
        assertEquals("切换前仍然用旧版本", 1L, before.effectiveVersion());
        assertEquals("但本地已经有下一期了", 2L, before.latestVersion());

        Readiness atSwitch = cache.readiness(PURPOSE, BASIS + DAY);
        assertEquals(Readiness.Status.READY, atSwitch.status());
        assertEquals("切换时刻不需要再去取一次", 2L, atSwitch.effectiveVersion());
    }

    @Test
    public void lateOlderVersionShouldNotBecomeLatest() {
        WarZoneSnapshot v1 = SyncFixtures.snapshot("2026-11-03", 1L, BASIS, BASIS + DAY, GROUPS_A);
        WarZoneSnapshot v2 = SyncFixtures.snapshot("2026-11-04", 2L, BASIS + DAY, -1L, GROUPS_B);

        cache.apply(v2);
        cache.apply(v1);

        assertEquals("乱序到达的旧版本不能把最新版本挤掉", 2L, cache.latest(PURPOSE).orElseThrow().snapshotVersion());
        assertTrue("旧版本仍要留着：按固定版本启动的活动要用它",
                cache.version(PURPOSE, 1L).isPresent());
        assertEquals("本地两份都要在", 2, cache.loaded(PURPOSE).size());
    }

    @Test
    public void digestMismatchShouldBeRejectedAndReportedAsNotReady() {
        WarZoneSnapshot good = SyncFixtures.snapshot("2026-11-03", 1L, BASIS, -1L, GROUPS_A);
        WarZoneSnapshot bad = SyncFixtures.corrupted(good);
        assertFalse("摘要不符的快照不能收下", bad.digestMatches());

        assertFalse(cache.apply(bad));

        assertTrue("坏副本不能进缓存", cache.latest(PURPOSE).isEmpty());
        Readiness readiness = cache.readiness(PURPOSE, BASIS + DAY);
        assertEquals(Readiness.Status.NOT_READY_DIGEST_MISMATCH, readiness.status());
        assertFalse(readiness.ready());
        assertTrue("原因要人可读，实际：" + readiness.reason(),
                readiness.reason().contains("摘要与内容不符"));
        assertFalse("拒绝要留痕（监控用）", cache.problems(PURPOSE).isEmpty());
    }

    @Test
    public void rejectedVersionShouldBeUsableAfterAGoodCopyArrives() {
        WarZoneSnapshot good = SyncFixtures.snapshot("2026-11-03", 1L, BASIS, -1L, GROUPS_A);
        cache.apply(SyncFixtures.corrupted(good));
        assertEquals(Readiness.Status.NOT_READY_DIGEST_MISMATCH,
                cache.readiness(PURPOSE, BASIS).status());

        assertTrue(cache.apply(good));
        assertEquals("同一版本后来收到了好副本，旧拒绝记录必须清掉",
                Readiness.Status.READY, cache.readiness(PURPOSE, BASIS).status());
    }

    @Test
    public void missingPeriodShouldReportTheGapInsteadOfFallingBackToThePreviousVersion() {
        WarZoneSnapshot v1 = SyncFixtures.snapshot("2026-11-03", 1L, BASIS, BASIS + DAY, GROUPS_A);
        WarZoneSnapshot v3 = SyncFixtures.snapshot("2026-11-05", 3L, BASIS + 3 * DAY, -1L, GROUPS_B);
        cache.apply(v1);
        cache.apply(v3);

        long inGap = BASIS + DAY + 1;
        Readiness readiness = cache.readiness(PURPOSE, inGap);
        assertEquals("§8.5：缺版本要明确 NOT_READY，不默默用上一期",
                Readiness.Status.NOT_READY_MISSING_VERSION, readiness.status());
        assertEquals(0L, readiness.effectiveVersion());
        assertEquals(3L, readiness.latestVersion());
        assertTrue("原因要指出空洞在哪，实际：" + readiness.reason(),
                readiness.reason().contains("空洞") && readiness.reason().contains("v1"));
        try {
            cache.snapshotFor(PURPOSE, inGap);
            fail("没有版本覆盖时必须抛，不能返回上一期");
        } catch (WarZoneNotPublishedException expected) {
            assertEquals(PURPOSE, expected.purpose());
        }
    }

    @Test
    public void missingPeriodAfterTheLastVersionShouldSaySo() {
        cache.apply(SyncFixtures.snapshot("2026-11-03", 1L, BASIS, BASIS + DAY, GROUPS_A));

        Readiness readiness = cache.readiness(PURPOSE, BASIS + 5 * DAY);
        assertEquals(Readiness.Status.NOT_READY_MISSING_VERSION, readiness.status());
        assertTrue("要区分「早于」与「晚于」，实际：" + readiness.reason(),
                readiness.reason().contains("晚于") && readiness.reason().contains("该周期没有发布版本"));
    }

    @Test
    public void nothingLoadedShouldReportNoData() {
        Readiness readiness = cache.readiness(PURPOSE, BASIS);
        assertEquals(Readiness.Status.NOT_READY_NO_DATA, readiness.status());
        assertEquals(0L, readiness.latestVersion());
        assertTrue(cache.latest(PURPOSE).isEmpty());
    }

    @Test
    public void sameVersionWithDifferentContentShouldKeepTheFirstAndRecordProblem() {
        WarZoneSnapshot first = SyncFixtures.snapshot("2026-11-03", 1L, BASIS, -1L, GROUPS_A);
        WarZoneSnapshot second = SyncFixtures.snapshot("2026-11-03", 1L, BASIS, -1L, GROUPS_B);
        assertTrue(cache.apply(first));

        assertFalse("同一版本号第二份内容不覆盖第一份", cache.apply(second));

        assertEquals("保留先到的那份（猜哪份对都是错的）", first.digest(),
                cache.latest(PURPOSE).orElseThrow().digest());
        assertTrue("冲突要留痕，实际：" + cache.problems(PURPOSE),
                cache.problems(PURPOSE).stream().anyMatch(text -> text.contains("两份不同内容")));
        assertEquals("我们手上的那份仍然可用", Readiness.Status.READY,
                cache.readiness(PURPOSE, BASIS).status());
    }

    @Test
    public void pruningShouldDropOldVersionsOnRequest() {
        cache.apply(SyncFixtures.snapshot("2026-11-03", 1L, BASIS, BASIS + DAY, GROUPS_A));
        cache.apply(SyncFixtures.snapshot("2026-11-04", 2L, BASIS + DAY, -1L, GROUPS_B));

        assertEquals(1, cache.pruneBelow(PURPOSE, 2L));
        assertTrue(cache.version(PURPOSE, 1L).isEmpty());
        assertNotNull(cache.latest(PURPOSE).orElse(null));
        assertEquals("不读时钟、不自动裁剪：只有显式调用才丢数据", 1, cache.loaded(PURPOSE).size());
    }

    @Test
    public void openEndedWindowShouldBeClosedWhenTheNextVersionArrives() {
        WarZoneSnapshot v1 = SyncFixtures.snapshot("2026-11-03", 1L, BASIS, -1L, GROUPS_A);
        WarZoneSnapshot v2 = SyncFixtures.snapshot("2026-11-04", 2L, BASIS + DAY, -1L, GROUPS_B);
        cache.apply(v1);
        assertEquals("下一期到达之前，v1 是「直到下一个版本」", -1L,
                cache.snapshotFor(PURPOSE, BASIS).effectiveToMs());

        cache.apply(v2);

        assertEquals("下一期到达后 v1 必须在切换点结束（否则切换不会发生）", BASIS + DAY,
                cache.snapshotFor(PURPOSE, BASIS).effectiveToMs());
        assertEquals(1L, cache.readiness(PURPOSE, BASIS + DAY - 1).effectiveVersion());
        assertEquals("切换时刻必须落到新版本上", 2L,
                cache.readiness(PURPOSE, BASIS + DAY).effectiveVersion());
    }

    @Test
    public void concurrentApplyShouldKeepEveryVersionAndTheNewestAsLatest() throws Exception {
        int count = 8;
        ExecutorService pool = Executors.newFixedThreadPool(count);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(count);
        try {
            for (int i = 1; i <= count; i++) {
                long version = i;
                pool.execute(() -> {
                    try {
                        start.await();
                        cache.apply(SyncFixtures.snapshot("2026-11-0" + (version % 10), version,
                                BASIS + version * DAY, BASIS + (version + 1) * DAY, GROUPS_A));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        done.countDown();
                    }
                });
            }
            start.countDown();
            assertTrue("并发写入没在 10 秒内完成", done.await(10, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }

        assertEquals("每一份都必须留下（不丢版本）", count, cache.loaded(PURPOSE).size());
        assertEquals(count, cache.latest(PURPOSE).orElseThrow().snapshotVersion());
        assertEquals("每个版本都要能按版本取回", count, cache.version(PURPOSE, count).orElseThrow()
                .snapshotVersion());
    }
}
