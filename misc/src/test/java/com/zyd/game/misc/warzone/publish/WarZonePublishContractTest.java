package com.zyd.game.misc.warzone.publish;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.List;
import java.util.Optional;

import org.junit.Test;

import com.zyd.game.misc.Fixtures;
import com.zyd.game.misc.warzone.PartitionPlan;
import com.zyd.game.misc.warzone.WarZoneNotPublishedException;
import com.zyd.game.misc.warzone.WarZoneRef;
import com.zyd.game.misc.warzone.WarZoneRule;
import com.zyd.game.misc.warzone.WarZoneSnapshot;
import com.zyd.game.misc.zone.ZoneDirectorySnapshot;
import com.zyd.game.misc.zone.ZoneStatus;

/**
 * 发布与查询契约的验收（任务书 §8.4 / §8.5）：幂等、冲突、未来生效、衔接、跨版本保持、
 * 无结果明确不可用。
 *
 * <p>这些性质靠<b>契约 + 参考实现</b>共同钉住：只测计算器测不到「重复发布会不会产生两个版本」，
 * 只测接口更测不到（接口没有行为）。参考实现同时充当任务书 §8.2 要求的「不连库的查询测试样例」。
 */
public class WarZonePublishContractTest {

    private static final long T0 = 1_000L * Fixtures.DAY;
    private static final long BASIS = T0 + 10 * Fixtures.DAY;
    private static final String PURPOSE = "ranking";
    private static final String PERIOD = "2026-11-03";
    /** 第二版通常是下一个周期；同周期再来一版属于「期内强改」，必须显式 FORCE。 */
    private static final String NEXT_PERIOD = "2026-11-04";

    private final InMemoryWarZoneStore store = new InMemoryWarZoneStore();
    private final SimpleWarZonePublicationService service = new SimpleWarZonePublicationService(store);

    private static ZoneDirectorySnapshot directory() {
        return Fixtures.directory(3L, T0,
                Fixtures.zone(1, T0, ZoneStatus.OPEN, 1),
                Fixtures.zone(2, T0 + Fixtures.DAY, ZoneStatus.OPEN, 2),
                Fixtures.zone(3, T0 + 2 * Fixtures.DAY, ZoneStatus.OPEN, 3));
    }

    private PartitionPlan plan(List<List<Integer>> groups) {
        return plan(PERIOD, groups);
    }

    /** 换期用：第二版通常是<b>下一个周期</b>（同周期再来一版属于「期内强改」，必须 FORCE）。 */
    private PartitionPlan plan(String periodKey, List<List<Integer>> groups) {
        return service.preview(Fixtures.explicit(PURPOSE, periodKey, 5L, groups), directory(), BASIS);
    }

    // ------------------------------------------------------------------ 发布

    @Test
    public void publishShouldAssignVersionAndBeQueryable() {
        PartitionPlan plan = plan(List.of(List.of(1, 2), List.of(3)));
        PublishResult result = service.publish(PURPOSE, plan, BASIS, -1L, 0L);

        assertTrue(result.published());
        assertEquals(1L, result.revision());
        assertEquals(1L, result.snapshotVersion());
        WarZoneSnapshot snapshot = store.snapshotFor(PURPOSE, BASIS);
        assertEquals(1L, snapshot.snapshotVersion());
        assertEquals(plan.digest(), snapshot.digest());
        assertEquals(new WarZoneRef(PURPOSE, PERIOD, 0), snapshot.warZoneOf(1));
        assertEquals(new WarZoneRef(PURPOSE, PERIOD, 1), snapshot.warZoneOf(3));
    }

    @Test
    public void repeatedPublishOfSameContentShouldBeIdempotent() {
        PartitionPlan plan = plan(List.of(List.of(1, 2), List.of(3)));
        service.publish(PURPOSE, plan, BASIS, -1L, 0L);
        PublishResult again = service.publish(PURPOSE, plan, BASIS, -1L, 1L);

        assertFalse("同内容重复发布不能产生新版本", again.published());
        assertEquals("幂等命中要带回已有版本号，调用方才能继续用", 1L, again.snapshotVersion());
        assertEquals(1L, store.currentRevision(PURPOSE));
        assertEquals(1, store.history(PURPOSE, BASIS, BASIS + Fixtures.DAY).size());
    }

    @Test
    public void staleRevisionShouldReturnConflictAndNotWrite() {
        PartitionPlan plan = plan(List.of(List.of(1, 2), List.of(3)));
        service.publish(PURPOSE, plan, BASIS, -1L, 0L);

        PartitionPlan other = plan(List.of(List.of(1), List.of(2, 3)));
        PublishResult conflict = service.publish(PURPOSE, other, BASIS + Fixtures.DAY, -1L, 0L);

        assertFalse("修订号过期必须拒绝写入", conflict.published());
        assertEquals("冲突要带回当前修订号，避免调用方再查一次", 1L, conflict.revision());
        assertTrue("冲突原因要人可读，实际：" + conflict.reason(), conflict.reason().contains("修订号已变化"));
        assertEquals("冲突时存储不能被改动", 1, store.history(PURPOSE, BASIS, BASIS + Fixtures.DAY).size());
        assertEquals("2026-11-03", store.latest(PURPOSE).orElseThrow().periodKey());
        assertTrue(store.latest(PURPOSE).orElseThrow().digestMatches());
    }

    // ------------------------------------------------------------------ 未来生效与衔接

    @Test
    public void futureVersionShouldNotBeEffectiveBeforeItsStart() {
        PartitionPlan v1 = plan(List.of(List.of(1, 2), List.of(3)));
        service.publish(PURPOSE, v1, BASIS, -1L, 0L);
        PartitionPlan v2 = plan(NEXT_PERIOD, List.of(List.of(1), List.of(2, 3)));
        long startV2 = BASIS + 2 * Fixtures.DAY;
        service.publish(PURPOSE, v2, startV2, -1L, 1L);

        assertEquals("提前发布不能让新版本立刻生效", 1L, store.snapshotFor(PURPOSE, BASIS).snapshotVersion());
        assertEquals(2L, store.snapshotFor(PURPOSE, startV2).snapshotVersion());
        assertEquals("起点前一毫秒仍是旧版本", 1L, store.snapshotFor(PURPOSE, startV2 - 1).snapshotVersion());
    }

    @Test
    public void previousVersionShouldEndWhereNewVersionStarts() {
        service.publish(PURPOSE, plan(List.of(List.of(1, 2), List.of(3))), BASIS, -1L, 0L);
        long startV2 = BASIS + 2 * Fixtures.DAY;
        service.publish(PURPOSE, plan(NEXT_PERIOD, List.of(List.of(1), List.of(2, 3))), startV2, -1L, 1L);

        WarZoneSnapshot v1 = store.snapshot(PURPOSE, 1L).orElseThrow();
        assertEquals("上一版本的终点必须被新版本顶住，否则同一时刻有两个答案", startV2, v1.effectiveToMs());
        assertTrue("裁剪终点不能改变内容摘要", v1.digestMatches());
    }

    @Test
    public void backdatedPublishShouldBeRejected() {
        service.publish(PURPOSE, plan(List.of(List.of(1, 2), List.of(3))), BASIS, -1L, 0L);
        try {
            service.publish(PURPOSE, plan(NEXT_PERIOD, List.of(List.of(1), List.of(2, 3))), BASIS - Fixtures.DAY, -1L, 1L);
            fail("倒填历史必须拒绝（要改历史只能发布新版本）");
        } catch (IllegalArgumentException expected) {
            assertTrue("消息要带两个时间点，实际：" + expected.getMessage(),
                    expected.getMessage().contains("from=" + BASIS)
                            && expected.getMessage().contains("from=" + (BASIS - Fixtures.DAY)));
        }
    }

    @Test
    public void sameInstantPublishShouldBeRejected() {
        service.publish(PURPOSE, plan(List.of(List.of(1, 2), List.of(3))), BASIS, -1L, 0L);
        try {
            service.publish(PURPOSE, plan(NEXT_PERIOD, List.of(List.of(1), List.of(2, 3))), BASIS, -1L, 1L);
            fail("同一时刻两个版本必须拒绝（snapshotFor 在该时刻会有两个答案）");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("新版本生效起点必须晚于上一版本"));
        }
    }

    @Test
    public void samePeriodRepublishShouldBeRejectedWithoutForce() {
        service.publish(PURPOSE, plan(List.of(List.of(1, 2), List.of(3))), BASIS, -1L, 0L);
        long midPeriod = BASIS + Fixtures.DAY;

        try {
            service.publish(PURPOSE, plan(PERIOD, List.of(List.of(1), List.of(2, 3))), midPeriod, -1L, 1L);
            fail("同一期再来一版会把这一期切成两段，NORMAL 必须拒绝");
        } catch (IllegalArgumentException expected) {
            assertTrue("消息要说明「需要显式 FORCE」，实际：" + expected.getMessage(),
                    expected.getMessage().contains("FORCE"));
        }
        assertEquals("被拒的强改不能留下任何痕迹", 1L, store.currentRevision(PURPOSE));
    }

    @Test
    public void forceShouldAllowSamePeriodRepublish() {
        service.publish(PURPOSE, plan(List.of(List.of(1, 2), List.of(3))), BASIS, -1L, 0L);
        long midPeriod = BASIS + Fixtures.DAY;

        PublishResult forced = service.publish(PURPOSE, plan(PERIOD, List.of(List.of(1), List.of(2, 3))),
                midPeriod, -1L, 1L, "gm#force", PublishMode.FORCE);

        assertTrue("FORCE 必须放行，实际：" + forced.reason(), forced.published());
        assertEquals(2L, forced.snapshotVersion());
        assertEquals("期内强改后，同一期确实分成两段（前半期 v1、后半期 v2）",
                1L, store.snapshotFor(PURPOSE, BASIS).snapshotVersion());
        assertEquals(2L, store.snapshotFor(PURPOSE, midPeriod).snapshotVersion());
    }

    @Test
    public void purposeMismatchShouldBeRejected() {
        PartitionPlan plan = plan(List.of(List.of(1, 2), List.of(3)));
        try {
            service.publish("cross_event", plan, BASIS, -1L, 0L);
            fail("拿 A 用途的预览结果发到 B 用途必须拒绝");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("用途不一致"));
        }
    }

    // ------------------------------------------------------------------ 跨版本保持

    @Test
    public void runningActivityShouldKeepItsFixedVersion() {
        service.publish(PURPOSE, plan(List.of(List.of(1, 2), List.of(3))), BASIS, -1L, 0L);
        WarZoneSnapshot fixed = store.snapshotFor(PURPOSE, BASIS);

        service.publish(PURPOSE, plan(NEXT_PERIOD, List.of(List.of(1), List.of(2, 3))), BASIS + Fixtures.DAY, -1L, 1L);

        assertEquals("已固定的快照对象不能被后来的发布改写", 1L, fixed.snapshotVersion());
        assertEquals(new WarZoneRef(PURPOSE, PERIOD, 0), fixed.warZoneOf(1));
        assertEquals(List.of(1, 2), fixed.warZone(new WarZoneRef(PURPOSE, PERIOD, 0)).zoneIds());
        assertEquals("按活动计划开始时间查询仍应拿到旧版本",
                1L, store.snapshotFor(PURPOSE, BASIS).snapshotVersion());
    }

    @Test
    public void reloadByVersionShouldReturnIdenticalContent() {
        service.publish(PURPOSE, plan(List.of(List.of(1, 2), List.of(3))), BASIS, -1L, 0L);
        WarZoneSnapshot loaded = store.snapshot(PURPOSE, 1L).orElseThrow();
        assertTrue("持久化回来的快照要能重算出同一个摘要", loaded.digestMatches());
        assertEquals(PERIOD, loaded.periodKey());
        assertEquals(3L, loaded.directoryVersion());
    }

    // ------------------------------------------------------------------ 无结果明确不可用

    @Test
    public void queryBeforeAnyPublishShouldFailLoudly() {
        try {
            store.snapshotFor(PURPOSE, BASIS);
            fail("从未发布时必须抛，不能返回空战区列表（那会被当成「确实没有战区」）");
        } catch (WarZoneNotPublishedException expected) {
            assertEquals(PURPOSE, expected.purpose());
            assertEquals(BASIS, expected.atMs());
            assertTrue(expected.getMessage().contains("没有可用的已发布战区版本"));
        }
        assertEquals(Optional.empty(), store.latestFor(PURPOSE));
        assertEquals(0, store.history(PURPOSE, BASIS, BASIS + Fixtures.DAY).size());
        assertEquals(0L, store.currentRevision(PURPOSE));
    }

    @Test
    public void queryOutsideAnyWindowShouldFailLoudly() {
        service.publish(PURPOSE, plan(List.of(List.of(1, 2), List.of(3))), BASIS, BASIS + Fixtures.DAY, 0L);
        try {
            store.snapshotFor(PURPOSE, BASIS + Fixtures.DAY);
            fail("版本已过期必须抛，不能默默用旧版本");
        } catch (WarZoneNotPublishedException expected) {
            assertEquals(BASIS + Fixtures.DAY, expected.atMs());
        }
    }

    @Test
    public void reverseIndexQueryShouldReturnNullForExcludedZone() {
        ZoneDirectorySnapshot directory = Fixtures.directory(1L, T0,
                Fixtures.zone(1, T0, ZoneStatus.OPEN, 1),
                Fixtures.zone(2, T0, ZoneStatus.CLOSED, 2));
        PartitionPlan plan = service.preview(
                Fixtures.explicit(PURPOSE, PERIOD, 1L, List.of(List.of(1))), directory, BASIS);
        service.publish(PURPOSE, plan, BASIS, -1L, 0L);

        assertNotNull(store.warZoneOf(PURPOSE, BASIS, 1));
        assertNull("被排除的服没有归属是合法结果", store.warZoneOf(PURPOSE, BASIS, 2));
    }

    @Test
    public void historyShouldFilterByWindow() {
        service.publish(PURPOSE, plan(List.of(List.of(1, 2), List.of(3))), BASIS, -1L, 0L);
        long startV2 = BASIS + 2 * Fixtures.DAY;
        service.publish(PURPOSE, plan(NEXT_PERIOD, List.of(List.of(1), List.of(2, 3))), startV2, -1L, 1L);

        assertEquals(2, store.history(PURPOSE, BASIS, startV2 + Fixtures.DAY).size());
        assertEquals("第一版在 startV2 之后已结束，不该被查出来",
                1, store.history(PURPOSE, startV2, startV2 + Fixtures.DAY).size());
        assertEquals(2L, store.history(PURPOSE, startV2, startV2 + Fixtures.DAY).get(0).snapshotVersion());
    }

    @Test
    public void effectiveWindowHelperShouldRejectNonAdvancingStart() {
        try {
            EffectiveWindows.replacedEnd(100L, 100L);
            fail("同一时刻必须拒绝");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("必须晚于上一版本"));
        }
        assertEquals(101L, EffectiveWindows.replacedEnd(100L, 101L));
    }

    @Test
    public void threeConsumersShouldSeeIdenticalMembersAndDigest() {
        // 任务书 §8.2 的验收：「同一版本在三个消费者中得到相同的成员、反向索引和内容摘要」。
        // 三个角色拿快照的方式不同（游戏服按当前时间、跨服按固定版本、GM 按最新），
        // 但拿到之后必须给出同一份答案 —— 否则「各进程各自算」的老问题会以另一种形式回来。
        service.publish(PURPOSE, plan(List.of(List.of(1, 2), List.of(3))), BASIS, -1L, 0L);

        WarZoneSnapshot gameServer = store.snapshotFor(PURPOSE, BASIS);
        WarZoneSnapshot crossServer = store.snapshot(PURPOSE, 1L).orElseThrow();
        WarZoneSnapshot gm = store.latestFor(PURPOSE).orElseThrow();

        assertEquals(gameServer.digest(), crossServer.digest());
        assertEquals(gameServer.digest(), gm.digest());
        assertEquals(gameServer.warZones(), crossServer.warZones());
        assertEquals(gameServer.warZones(), gm.warZones());
        for (int zoneId : List.of(1, 2, 3)) {
            assertEquals(gameServer.warZoneOf(zoneId), crossServer.warZoneOf(zoneId));
            assertEquals(gameServer.warZoneOf(zoneId), gm.warZoneOf(zoneId));
        }
    }

    @Test
    public void previewShouldBeSideEffectFree() {        PartitionPlan plan = plan(List.of(List.of(1, 2), List.of(3)));
        assertNotNull(plan);
        assertEquals(0L, store.currentRevision(PURPOSE));
        assertEquals(Optional.empty(), store.latest(PURPOSE));
        WarZoneRule rule = Fixtures.explicit(PURPOSE, PERIOD, 5L, List.of(List.of(1, 2), List.of(3)));
        assertEquals(plan.digest(), service.preview(rule, directory(), BASIS).digest());
    }
}