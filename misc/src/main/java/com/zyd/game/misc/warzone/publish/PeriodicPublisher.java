package com.zyd.game.misc.warzone.publish;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;

import com.zyd.game.misc.warzone.PartitionPlan;
import com.zyd.game.misc.warzone.WarZoneRule;
import com.zyd.game.misc.warzone.WarZoneRuleException;
import com.zyd.game.misc.warzone.WarZoneSnapshot;
import com.zyd.game.misc.zone.ZoneDirectorySnapshot;

/**
 * 周期发布任务：<b>为当前与下一个周期补齐已发布版本</b>，人工发布优先，冲突让出重试。
 *
 * <p><b>「自动不覆盖人工」怎么做到</b>：不靠「来源字段」，靠<b>周期命中</b> ——
 * 只要该周期的时间窗里已经有任何一个已发布版本（人工或自动都算），本轮就记
 * {@code ALREADY_PUBLISHED} 并跳过。理由：§8.4 要求「某周期已有人工作出的指定发布，
 * 自动任务不覆盖」，而「谁发的」是发布记录的事；调度只需要知道「这个周期已经有版本了」。
 * 这样仓储契约不必为了调度多一个字段，也就不会出现「来源字段没写对导致自动覆盖了人工」。
 *
 * <p><b>为什么同时看当前与下一个周期</b>：只看下一个会在首次部署时留下一个空窗
 * （当前周期永远没有版本）；只看当前会在「提前一天准备」时来不及。两个都看，
 * 代价只是多一次仓储查询。
 *
 * <p><b>基准时间取周期的生效起点</b>（{@link PublicationSchedule.PeriodWindow#basisMs()}）：
 * 提前一天跑任务时，按运行时刻算开服天数会把「活动开始时已满足条件」的服错误排除（§8.4）。
 *
 * <p><b>目录快照每次 tick 读一次</b>：{@code Supplier} 只在需要发布时调用一次，
 * 保证同一轮里所有周期用的是同一份目录（分次读会拿到两个版本）。
 *
 * <p><b>并发</b>：本类无状态（协作者都必须是线程安全的）；但<b>它不保证集群只发布一次</b> ——
 * 唯一性由仓储的乐观锁（{@code expectedRevision}）保证。多节点同时 tick 时，
 * 只有一个赢，其余记 {@code CONFLICT} 并在下一轮看到 {@code ALREADY_PUBLISHED}。
 */
public final class PeriodicPublisher {

    /**
     * 自动周期发布写进发布记录的来源。
     *
     * <p><b>为什么是一个固定字符串而不是 null</b>：发布记录要能回答「是谁改的」，
     * 而「自动发的」本身就是一个有价值的答案 —— 事后看到 {@code system:periodic} 就知道
     * 不是人操作，排查方向直接变成「看调度与规则」，而不是「查是谁按的按钮」。
     */
    public static final String SYSTEM_OPERATOR = "system:periodic";

    private final PublicationSchedule schedule;
    private final WarZoneRuleSource rules;
    private final Supplier<ZoneDirectorySnapshot> directorySource;
    private final WarZonePublicationService service;
    private final WarZoneRepository repository;

    public PeriodicPublisher(PublicationSchedule schedule, WarZoneRuleSource rules,
                             Supplier<ZoneDirectorySnapshot> directorySource,
                             WarZonePublicationService service, WarZoneRepository repository) {
        this.schedule = Objects.requireNonNull(schedule, "schedule");
        this.rules = Objects.requireNonNull(rules, "rules");
        this.directorySource = Objects.requireNonNull(directorySource, "directorySource");
        this.service = Objects.requireNonNull(service, "service");
        this.repository = Objects.requireNonNull(repository, "repository");
    }

    /**
     * 跑一轮。
     *
     * @param nowMs 当前时刻（显式传入，便于用例注入；不读墙上时钟）
     * @return 每个被检查周期的处置（含「没做事」的原因）
     */
    public TickReport tick(long nowMs) {
        PublicationSchedule.PeriodWindow current = schedule.windowFor(nowMs);
        PublicationSchedule.PeriodWindow next = schedule.nextAfter(nowMs);
        List<TickReport.PeriodDecision> decisions = new ArrayList<>(2);
        decisions.add(handle(current, nowMs));
        decisions.add(handle(next, nowMs));
        return new TickReport(nowMs, decisions);
    }

    private TickReport.PeriodDecision handle(PublicationSchedule.PeriodWindow window, long nowMs) {
        String purpose = schedule.purpose();
        boolean overdue = nowMs > schedule.prepareDeadlineAt(window);

        // 1. 该周期已经有版本了（人工或自动）—— 自动不覆盖人工，就在这里生效。
        List<WarZoneSnapshot> existing = repository.history(purpose, window.effectiveFromMs(),
                window.effectiveToMs());
        if (!existing.isEmpty()) {
            WarZoneSnapshot published = existing.get(0);
            return decision(window, TickReport.Action.ALREADY_PUBLISHED,
                    "该周期已有版本 v" + published.snapshotVersion() + "（摘要 " + published.digest() + "）",
                    published.snapshotVersion(), overdue);
        }

        // 2. 还没到允许发布的时刻。
        if (nowMs < schedule.dueAt(window)) {
            return decision(window, TickReport.Action.NOT_DUE,
                    "允许发布时刻是 " + schedule.dueAt(window) + "，现在 " + nowMs, 0L, overdue);
        }

        // 3. 这一期要不要发？三态：不开（合法）/ 缺配置（告警）/ 有规则。
        RuleLookup lookup;
        try {
            lookup = rules.ruleFor(purpose, window.periodKey());
        } catch (RuntimeException e) {
            return decision(window, TickReport.Action.FAILED, "读取规则失败：" + e, 0L, overdue);
        }
        if (lookup == null) {
            // 契约要求返回三态；返回 null 是实现写错了，不能当成「不开」静默放过。
            return decision(window, TickReport.Action.FAILED,
                    "规则来源返回了 null（应当返回 RuleLookup 三态）", 0L, overdue);
        }
        if (lookup instanceof RuleLookup.NotScheduled notScheduled) {
            // 「这一期不开」是合法状态（循环时间类 / 停开一期），不进告警。
            return decision(window, TickReport.Action.NOT_SCHEDULED, notScheduled.reason(), 0L, overdue);
        }
        if (lookup instanceof RuleLookup.Missing missing) {
            return decision(window, TickReport.Action.NO_RULE,
                    "周期 " + window.periodKey() + " 该发版本但规则取不到：" + missing.reason()
                            + "（不会退回用上一周期的规则）", 0L, overdue);
        }
        WarZoneRule rule = ((RuleLookup.Found) lookup).rule();
        if (!rule.purpose().equals(purpose)) {
            return decision(window, TickReport.Action.FAILED,
                    "规则用途不一致：规则 purpose=" + rule.purpose() + "，调度 purpose=" + purpose, 0L, overdue);
        }

        // 4. 计算 + 发布。规则校验失败要进报告，不能让整轮 tick 中断（后面那个周期还要发）。
        PartitionPlan plan;
        try {
            plan = service.preview(rule, directorySource.get(), window.basisMs());
        } catch (WarZoneRuleException e) {
            return decision(window, TickReport.Action.FAILED, "规则校验失败：" + e.getMessage(), 0L, overdue);
        } catch (RuntimeException e) {
            return decision(window, TickReport.Action.FAILED, "计算失败：" + e, 0L, overdue);
        }

        PublishResult result;
        try {
            result = service.publish(purpose, plan, window.effectiveFromMs(), window.effectiveToMs(),
                    repository.currentRevision(purpose), SYSTEM_OPERATOR, PublishMode.NORMAL);
        } catch (RuntimeException e) {
            return decision(window, TickReport.Action.FAILED, "发布失败：" + e, 0L, overdue);
        }

        if (result.published()) {
            return decision(window, TickReport.Action.PUBLISHED, "ok", result.snapshotVersion(), overdue);
        }
        if (result.snapshotVersion() > 0) {
            // 幂等命中：内容与当前版本相同，不产生新版本（正常情况，不是告警）。
            return decision(window, TickReport.Action.ALREADY_PUBLISHED,
                    "内容与已有版本相同：" + result.reason(), result.snapshotVersion(), overdue);
        }
        return decision(window, TickReport.Action.CONFLICT, result.reason(), 0L, overdue);
    }

    private static TickReport.PeriodDecision decision(PublicationSchedule.PeriodWindow window,
                                                      TickReport.Action action, String reason,
                                                      long snapshotVersion, boolean overdue) {
        return new TickReport.PeriodDecision(window.periodKey(), window.effectiveFromMs(),
                window.effectiveToMs(), action, reason, snapshotVersion, overdue);
    }
}