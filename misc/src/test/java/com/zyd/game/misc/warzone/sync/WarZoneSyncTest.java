package com.zyd.game.misc.warzone.sync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.List;
import java.util.Optional;

import org.junit.Before;
import org.junit.Test;

import com.zyd.game.misc.warzone.WarZoneSnapshot;

/**
 * 刷新驱动器：拉取结果（{@link SyncReport}）与本地就绪（{@link Readiness}）是两件事。
 *
 * <p>最容易做错的一条是「把传输故障当成没发布」—— 那样节点会带着旧数据继续跑，
 * 而没有任何地方报错。{@code sourceFailureShouldBeReported...} 就是钉这条的。
 */
public class WarZoneSyncTest {

    private static final long DAY = SyncFixtures.DAY;
    private static final long BASIS = SyncFixtures.BASIS;
    private static final String PURPOSE = SyncFixtures.PURPOSE;
    private static final List<List<Integer>> GROUPS_A = List.of(List.of(1, 2), List.of(3, 4));
    private static final List<List<Integer>> GROUPS_B = List.of(List.of(1), List.of(2, 3, 4));

    private ProgrammableSource source;
    private WarZoneNodeCache cache;
    private WarZoneSync sync;

    @Before
    public void setUp() {
        source = new ProgrammableSource();
        cache = new WarZoneNodeCache();
        sync = new WarZoneSync(source, cache);
    }

    @Test
    public void pullShouldLoadTheLatestVersionAndReportReady() {
        source.latest = SyncFixtures.snapshot("2026-11-03", 1L, BASIS, -1L, GROUPS_A);

        SyncReport report = sync.pull(PURPOSE, BASIS + DAY);

        assertEquals(SyncReport.Outcome.UPDATED, report.outcome());
        assertEquals(1L, report.fetchedVersion());
        assertFalse(report.failed());
        assertTrue("拉到之后必须就绪，实际：" + report.describe(), report.ready());
        assertEquals(1L, cache.latest(PURPOSE).orElseThrow().snapshotVersion());
    }

    @Test
    public void pullShouldPreloadTheFutureVersionSoTheSwitchNeedsNoSecondFetch() {
        source.latest = SyncFixtures.snapshot("2026-11-03", 1L, BASIS, BASIS + DAY, GROUPS_A);
        sync.pull(PURPOSE, BASIS + DAY / 2);
        assertEquals("第一次只有当期", 1L, cache.latest(PURPOSE).orElseThrow().snapshotVersion());

        // 下一期提前发布（未来生效）：这次刷新就要把它取进来。
        source.latest = SyncFixtures.snapshot("2026-11-04", 2L, BASIS + DAY, -1L, GROUPS_B);
        SyncReport report = sync.pull(PURPOSE, BASIS + DAY / 2);

        assertEquals(SyncReport.Outcome.UPDATED, report.outcome());
        assertEquals("预加载：切换前手上已有下一期", 2L, cache.latest(PURPOSE).orElseThrow().snapshotVersion());
        assertEquals("切换前仍然用当期", 1L, report.readiness().effectiveVersion());
        assertEquals("切换时刻不需要再拉一次", Readiness.Status.READY,
                cache.readiness(PURPOSE, BASIS + DAY).status());
        assertEquals(2L, cache.readiness(PURPOSE, BASIS + DAY).effectiveVersion());
    }

    @Test
    public void repeatedPullOfTheSameVersionShouldNotCountAsNew() {
        source.latest = SyncFixtures.snapshot("2026-11-03", 1L, BASIS, -1L, GROUPS_A);
        sync.pull(PURPOSE, BASIS);

        SyncReport second = sync.pull(PURPOSE, BASIS);

        assertEquals("同一版本重复拉取是常态（轮询），不能每次都算「更新」",
                SyncReport.Outcome.UNCHANGED, second.outcome());
        assertTrue(second.ready());
    }

    @Test
    public void nothingPublishedShouldNotBeConfusedWithFailure() {
        SyncReport report = sync.pull(PURPOSE, BASIS);

        assertEquals(SyncReport.Outcome.NOTHING_PUBLISHED, report.outcome());
        assertFalse("「还没发布」不是故障", report.failed());
        assertEquals(Readiness.Status.NOT_READY_NO_DATA, report.readiness().status());
        assertFalse(report.ready());
        assertEquals("", report.failure());
    }

    @Test
    public void sourceFailureShouldBeReportedAndNotDowngradedToNotPublished() {
        source.latest = SyncFixtures.snapshot("2026-11-03", 1L, BASIS, -1L, GROUPS_A);
        sync.pull(PURPOSE, BASIS);
        source.failure = new IllegalStateException("连接被拒绝");

        SyncReport report = sync.pull(PURPOSE, BASIS);

        assertEquals("传输故障必须与「没发布」分开报告", SyncReport.Outcome.FAILED, report.outcome());
        assertTrue(report.failed());
        assertTrue("失败原因要带类名，实际：" + report.failure(),
                report.failure().contains("IllegalStateException") && report.failure().contains("连接被拒绝"));
        assertTrue("本地数据仍然可用（用旧数据 + 告警，而不是停摆）", report.ready());
        assertTrue(report.describe().contains("FAILED"));
    }

    @Test
    public void pullVersionShouldFetchAPinnedVersionOnDemand() {
        source.latest = SyncFixtures.snapshot("2026-11-04", 2L, BASIS + DAY, -1L, GROUPS_B);
        source.versionOne = SyncFixtures.snapshot("2026-11-03", 1L, BASIS, BASIS + DAY, GROUPS_A);

        Optional<WarZoneSnapshot> pinned = sync.pullVersion(PURPOSE, 1L);

        assertTrue("跨服按固定版本启动：本地没有就要去取", pinned.isPresent());
        assertEquals(1L, pinned.get().snapshotVersion());
        assertEquals("取回来之后进缓存", 1L, cache.version(PURPOSE, 1L).orElseThrow().snapshotVersion());
        assertEquals("本地没有的版本不能退化成「用最新」", Optional.empty(), sync.pullVersion(PURPOSE, 99L));
    }

    @Test
    public void pullVersionShouldNotHandOutARejectedCopy() {
        WarZoneSnapshot good = SyncFixtures.snapshot("2026-11-03", 1L, BASIS, -1L, GROUPS_A);
        source.versionOne = SyncFixtures.corrupted(good);

        Optional<WarZoneSnapshot> pinned = sync.pullVersion(PURPOSE, 1L);

        assertTrue("摘要不符的快照不能交给调用方", pinned.isEmpty());
        assertTrue("拒绝要留痕", !cache.problems(PURPOSE).isEmpty());
        assertEquals(Readiness.Status.NOT_READY_DIGEST_MISMATCH,
                cache.readiness(PURPOSE, BASIS).status());
    }

    /** 可编程来源：把「拉到了什么 / 抛什么」直接写进字段，用例读起来就是一条结论。 */
    private static final class ProgrammableSource implements WarZoneSnapshotSource {

        private WarZoneSnapshot latest;
        private WarZoneSnapshot versionOne;
        private RuntimeException failure;

        @Override
        public Optional<WarZoneSnapshot> latest(String purpose) {
            if (failure != null) {
                throw failure;
            }
            return Optional.ofNullable(latest);
        }

        @Override
        public Optional<WarZoneSnapshot> version(String purpose, long snapshotVersion) {
            if (failure != null) {
                throw failure;
            }
            return Optional.ofNullable(versionOne)
                    .filter(snapshot -> snapshot.snapshotVersion() == snapshotVersion);
        }
    }
}
