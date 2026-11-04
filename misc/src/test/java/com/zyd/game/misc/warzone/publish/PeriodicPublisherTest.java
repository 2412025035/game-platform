package com.zyd.game.misc.warzone.publish;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.Test;

import com.zyd.game.misc.Fixtures;
import com.zyd.game.misc.warzone.PartitionPlan;
import com.zyd.game.misc.warzone.RemainderPolicy;
import com.zyd.game.misc.warzone.WarZonePartitionCalculator;
import com.zyd.game.misc.warzone.WarZoneRule;
import com.zyd.game.misc.warzone.WarZoneSnapshot;
import com.zyd.game.misc.zone.ZoneDirectorySnapshot;
import com.zyd.game.misc.zone.ZoneStatus;

/**
 * 周期发布任务的验收（任务书 §8.4 / §8.5）：自动不覆盖人工、幂等、冲突让出、
 * 没规则要告警、一个周期失败不拖累另一个周期、基准时间取生效起点。
 *
 * <p>全部时间都是显式常量，没有 {@code Thread.sleep}、没有 {@code Clock}、没有墙上时钟 ——
 * 所以这些用例在任何机器上都是同一条路径。
 */
public class PeriodicPublisherTest {

    private static final long HOUR = 3_600_000L;
    private static final long DAY = 86_400_000L;
    private static final ZoneOffset CST = ZoneOffset.ofHours(8);

    /** 2026-11-03 00:00 (UTC+8)。 */
    private static final long NOV3 = 1_793_635_200_000L;
    /** 2026-11-02 00:00 (UTC+8)。 */
    private static final long NOV2 = NOV3 - DAY;
    /** 2026-10-31 00:00 (UTC+8)。 */
    private static final long OCT31 = NOV3 - 3 * DAY;

    private static final String PURPOSE = "ranking";

    private final InMemoryWarZoneStore store = new InMemoryWarZoneStore();
    private final SimpleWarZonePublicationService service = new SimpleWarZonePublicationService(store);
    private final PublicationSchedule schedule = new PublicationSchedule(PURPOSE, CST, 1, 6 * HOUR, 2 * HOUR);

    private static ZoneDirectorySnapshot directory() {
        return Fixtures.directory(1L, OCT31,
                Fixtures.zone(1, OCT31, ZoneStatus.OPEN, 1),
                Fixtures.zone(2, OCT31 - 10 * DAY, ZoneStatus.OPEN, 2),
                Fixtures.zone(3, OCT31 - 10 * DAY, ZoneStatus.OPEN, 3));
    }

    private WarZoneRule explicitRule(String periodKey, List<List<Integer>> groups) {
        return Fixtures.explicit(PURPOSE, periodKey, 1L, groups);
    }

    private PeriodicPublisher publisher(Map<String, WarZoneRule> rulesByPeriod) {
        return publisher((purpose, periodKey) -> {
            WarZoneRule rule = rulesByPeriod.get(periodKey);
            return rule == null ? RuleLookup.missing("该期未配置规则") : RuleLookup.found(rule);
        });
    }

    private PeriodicPublisher publisher(WarZoneRuleSource ruleSource) {
        return new PeriodicPublisher(schedule, ruleSource, PeriodicPublisherTest::directory, service, store);
    }

    private Map<String, WarZoneRule> allPeriodsSameRule() {
        Map<String, WarZoneRule> rules = new HashMap<>();
        for (String key : List.of("2026-11-02", "2026-11-03", "2026-11-04", "2026-11-05")) {
            rules.put(key, explicitRule(key, List.of(List.of(1, 2), List.of(3))));
        }
        return rules;
    }

    private WarZoneSnapshot publishManually(PublicationSchedule.PeriodWindow window,
                                            List<List<Integer>> groups) {
        PartitionPlan plan = service.preview(explicitRule(window.periodKey(), groups), directory(),
                window.basisMs());
        service.publish(PURPOSE, plan, window.effectiveFromMs(), window.effectiveToMs(),
                store.currentRevision(PURPOSE));
        return store.latest(PURPOSE).orElseThrow();
    }

    // ------------------------------------------------------------------ 基本行为

    @Test
    public void firstTickShouldPublishCurrentPeriodAndSkipNextWhenNotDue() {
        TickReport report = publisher(allPeriodsSameRule()).tick(NOV3 + HOUR);

        assertEquals(2, report.decisions().size());
        assertEquals(TickReport.Action.PUBLISHED, report.decisions().get(0).action());
        assertEquals("2026-11-03", report.decisions().get(0).periodKey());
        assertEquals(1L, report.decisions().get(0).snapshotVersion());
        assertEquals("提前量 6 小时，此刻还没到 11-04 的允许发布时刻",
                TickReport.Action.NOT_DUE, report.decisions().get(1).action());
        assertTrue(report.publishedAnything());
        assertTrue("没有告警，实际：" + report.summary(), report.alerts().isEmpty());

        WarZoneSnapshot published = store.snapshotFor(PURPOSE, NOV3 + HOUR);
        assertEquals(NOV3, published.effectiveFromMs());
        assertEquals(NOV3 + DAY, published.effectiveToMs());
    }

    @Test
    public void repeatedTickShouldNotCreateSecondVersion() {
        PeriodicPublisher publisher = publisher(allPeriodsSameRule());
        publisher.tick(NOV3 + HOUR);
        long revisionAfterFirst = store.currentRevision(PURPOSE);

        TickReport second = publisher.tick(NOV3 + HOUR);
        assertEquals(TickReport.Action.ALREADY_PUBLISHED, second.decisions().get(0).action());
        assertEquals("重复执行不能产生新版本（§8.5「重复运行同一周期不能生成两个生效版本」）",
                revisionAfterFirst, store.currentRevision(PURPOSE));
        assertFalse(second.publishedAnything());
    }

    @Test
    public void nextPeriodShouldBePublishedOnceItBecomesDue() {
        PeriodicPublisher publisher = publisher(allPeriodsSameRule());
        publisher.tick(NOV3 + HOUR);
        // 11-04 的允许发布时刻 = 11-04 00:00 - 6h = 11-03 18:00
        TickReport report = publisher.tick(NOV3 + 19 * HOUR);

        assertEquals(TickReport.Action.ALREADY_PUBLISHED, report.decisions().get(0).action());
        assertEquals(TickReport.Action.PUBLISHED, report.decisions().get(1).action());
        assertEquals("2026-11-04", report.decisions().get(1).periodKey());
        assertEquals("上一版本必须在新版本起点处结束",
                NOV3 + DAY, store.snapshot(PURPOSE, 1L).orElseThrow().effectiveToMs());
    }

    // ------------------------------------------------------------------ 自动不覆盖人工

    @Test
    public void manualPublicationShouldNotBeOverwrittenByAutomaticTick() {
        PeriodicPublisher publisher = publisher(allPeriodsSameRule());
        publisher.tick(NOV3 + HOUR);
        PublicationSchedule.PeriodWindow nextWindow = schedule.nextAfter(NOV3 + HOUR);
        WarZoneSnapshot manual = publishManually(nextWindow, List.of(List.of(1), List.of(2, 3)));
        String manualDigest = manual.digest();

        TickReport report = publisher.tick(NOV3 + 19 * HOUR);
        TickReport.PeriodDecision decision = report.decisions().get(1);
        assertEquals("该周期已有人工发布，自动任务不能覆盖",
                TickReport.Action.ALREADY_PUBLISHED, decision.action());
        assertEquals(manual.snapshotVersion(), decision.snapshotVersion());
        assertEquals("内容必须还是人工那份", manualDigest, store.latest(PURPOSE).orElseThrow().digest());
    }

    // ------------------------------------------------------------------ 告警与失败可见

    @Test
    public void missingRuleShouldBeReportedAsAlertWhenOverdue() {
        Map<String, WarZoneRule> rules = allPeriodsSameRule();
        rules.remove("2026-11-03");
        // 11-03 的准备截止 = 11-03 00:00 - 2h = 11-02 22:00；此刻已过
        TickReport report = publisher(rules).tick(NOV3 + HOUR);

        TickReport.PeriodDecision current = report.decisions().get(0);
        assertEquals(TickReport.Action.NO_RULE, current.action());
        assertTrue("已过准备截止仍无版本必须标记 overdue", current.overdue());
        assertEquals(1, report.alerts().size());
        assertTrue("原因要说明「不会退回上一周期的规则」，实际：" + current.reason(),
                current.reason().contains("不会退回用上一周期的规则"));
    }

    @Test
    public void notScheduledPeriodShouldNotBeReportedAsAlert() {
        // 「这一期不开」是合法状态（循环时间类 / 停开一期）：过了准备截止也不该告警
        TickReport report = publisher((purpose, periodKey) -> RuleLookup.notScheduled("该期活动未开放"))
                .tick(NOV3 + HOUR);

        TickReport.PeriodDecision current = report.decisions().get(0);
        assertEquals(TickReport.Action.NOT_SCHEDULED, current.action());
        assertTrue("仍然要标记 overdue（事实是「过了截止」）", current.overdue());
        assertTrue("但「不开」不是告警，实际告警：" + report.alerts(),
                report.alerts().isEmpty());
        assertEquals("该期活动未开放", current.reason());
    }

    @Test
    public void invalidRuleShouldFailOnlyThatPeriod() {
        Map<String, WarZoneRule> rules = allPeriodsSameRule();
        // 漏掉 zoneId=3 → MISSING_ZONE（OPEN 却没人收走）
        rules.put("2026-11-03", explicitRule("2026-11-03", List.of(List.of(1, 2))));
        TickReport report = publisher(rules).tick(NOV3 + 19 * HOUR);

        TickReport.PeriodDecision current = report.decisions().get(0);
        assertEquals(TickReport.Action.FAILED, current.action());
        assertTrue("失败原因要带上校验细节，实际：" + current.reason(),
                current.reason().contains("规则校验失败") && current.reason().contains("zoneId=3"));
        assertEquals("一个周期失败不能拖累另一个周期",
                TickReport.Action.PUBLISHED, report.decisions().get(1).action());
    }

    @Test
    public void conflictShouldBeReportedAndLeftForRetry() {
        publisher(allPeriodsSameRule()).tick(NOV3 + HOUR);
        PublicationSchedule.PeriodWindow nextWindow = schedule.nextAfter(NOV3 + HOUR);

        // 模拟「另一个节点先发布了」：本节点读到的修订号永远比存储落后 1。
        WarZoneRepository staleView = new StaleRevisionRepository(store);
        PeriodicPublisher racing = new PeriodicPublisher(schedule,
                (purpose, periodKey) -> RuleLookup.found(
                        explicitRule(periodKey, List.of(List.of(1, 2), List.of(3)))),
                PeriodicPublisherTest::directory, service, staleView);

        TickReport report = racing.tick(NOV3 + 19 * HOUR);
        TickReport.PeriodDecision decision = report.decisions().get(1);
        assertEquals(TickReport.Action.CONFLICT, decision.action());
        assertTrue("冲突要带回当前修订号与原因，实际：" + decision.reason(),
                decision.reason().contains("修订号已变化"));
        assertEquals("冲突时不能写入", 1L, store.latest(PURPOSE).orElseThrow().snapshotVersion());
        assertEquals(nextWindow.effectiveFromMs(), schedule.nextAfter(NOV3 + HOUR).effectiveFromMs());
    }

    // ------------------------------------------------------------------ 基准时间

    @Test
    public void basisTimeShouldBePeriodStartNotTickTime() {
        // zoneId=1 在 10-31 00:00 开服：到 11-03 00:00 正好 3 天，到 11-02 20:00 只有 2 天多。
        ZoneDirectorySnapshot directory = directory();
        WarZoneRule rule = Fixtures.grouped(PURPOSE, "2026-11-03", 1L, 1, 3, RemainderPolicy.REJECT);

        assertEquals("按 tick 时刻（11-02 20:00）算，zone1 不足 3 天，会被排除",
                2, WarZonePartitionCalculator.plan(rule, directory, NOV2 + 20 * HOUR).groups().size());        assertEquals("按生效起点（11-03 00:00）算，zone1 刚好满 3 天，必须包含",
                3, WarZonePartitionCalculator.plan(rule, directory, NOV3).groups().size());

        // 端到端：先手工补上 11-02，再让任务在 11-02 20:00 提前准备 11-03。
        publishManually(schedule.windowFor(NOV2 + 20 * HOUR), List.of(List.of(1, 2, 3)));
        Map<String, WarZoneRule> rules = new HashMap<>();
        rules.put("2026-11-03", rule);
        TickReport report = publisher(rules).tick(NOV2 + 20 * HOUR);
        assertEquals(TickReport.Action.PUBLISHED, report.decisions().get(1).action());

        WarZoneSnapshot prepared = store.snapshotFor(PURPOSE, NOV3 + HOUR);
        assertEquals("提前准备出来的版本必须包含刚够开服天数的服",
                3, prepared.warZones().size());
    }

    // ------------------------------------------------------------------ 报告本身

    @Test
    public void summaryShouldMentionActionAndVersion() {
        TickReport report = publisher(allPeriodsSameRule()).tick(NOV3 + HOUR);
        assertTrue("摘要要能直接读，实际：" + report.summary(),
                report.summary().contains("2026-11-03 PUBLISHED v1")
                        && report.summary().contains("2026-11-04 NOT_DUE"));
    }

    /** 让「读修订号」永远落后 1，用来稳定复现并发发布冲突。 */
    private static final class StaleRevisionRepository implements WarZoneRepository {

        private final InMemoryWarZoneStore delegate;

        private StaleRevisionRepository(InMemoryWarZoneStore delegate) {
            this.delegate = delegate;
        }

        @Override
        public Optional<WarZoneSnapshot> latest(String purpose) {
            return delegate.latest(purpose);
        }

        @Override
        public Optional<WarZoneSnapshot> snapshot(String purpose, long snapshotVersion) {
            return delegate.snapshot(purpose, snapshotVersion);
        }

        @Override
        public List<WarZoneSnapshot> history(String purpose, long fromMs, long toMs) {
            return delegate.history(purpose, fromMs, toMs);
        }

        @Override
        public long currentRevision(String purpose) {
            return Math.max(0L, delegate.currentRevision(purpose) - 1L);
        }

        @Override
        public PublishResult append(String purpose, PartitionPlan plan, long effectiveFromMs,
                                    long effectiveToMs, long expectedRevision, String operator, PublishMode mode) {
            return delegate.append(purpose, plan, effectiveFromMs, effectiveToMs, expectedRevision, operator, mode);
        }
    }
}