package com.zyd.game.misc.warzone.publish;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * 一次周期任务 tick 的<b>结果说明</b>：每个被检查的周期做了什么、为什么。
 *
 * <p><b>为什么要有它</b>：周期任务最危险的失败是<b>静默跳过</b> —— 没发布、没报错、活动开始时才发现
 * 没有版本。所以每个周期都必须留下一条 {@link PeriodDecision}，包括「没到时间」「没有规则」
 * 这些「正常但没做事」的情况。判据一句话：<b>事后能只靠这个对象回答「那一晚它为什么没发布」</b>。
 *
 * <p><b>为什么 {@link Action#FAILED} 不往外抛</b>：一个周期的规则写错不该让整轮 tick 中断
 * （否则后面那个「明天要用」的周期也跟着不发）。但失败必须<b>带原因进报告</b>，
 * 并让 {@link #alerts()} 能把它挑出来 —— 这不是吞异常，是把「一条失败」与「整轮失败」分开。
 *
 * <p><b>并发</b>：不可变。
 *
 * @param nowMs     本次 tick 的「当前时刻」（显式传入，不读墙上时钟）
 * @param decisions 每个被检查周期的决定（按检查顺序：先当前周期，再下一个周期）
 */
public record TickReport(long nowMs, List<PeriodDecision> decisions) {

    public TickReport {
        Objects.requireNonNull(decisions, "decisions");
        decisions = List.copyOf(decisions);
    }

    /** 一个周期的处置结果。 */
    public enum Action {

        /** 本轮真的发布了新版本。 */
        PUBLISHED,

        /** 该周期已有版本（自动或人工发布的），本轮不重复发布 —— 这就是「自动不覆盖人工」。 */
        ALREADY_PUBLISHED,

        /** 还没到允许发布的时刻。 */
        NOT_DUE,

        /**
         * 这一期<b>不开</b>（合法状态：循环时间类已由既有版本覆盖、或运营停开一期）。
         *
         * <p><b>不是告警</b>：与 {@link #NO_RULE} 的区别就在这里 —— 后者是「该开却没配置」。
         */
        NOT_SCHEDULED,

        /** 该周期<b>应当</b>发版本，但规则取不到（<b>告警项</b>：到截止时间仍无规则就发不出版本）。 */
        NO_RULE,

        /** 乐观锁冲突：期间有别人发布过，本轮让出，下一轮重试。 */
        CONFLICT,

        /** 计算或发布过程失败（规则校验不通过、用途不一致、目录不可用等），原因在 {@code reason} 里。 */
        FAILED
    }

    /**
     * 一个周期的决定。
     *
     * @param periodKey       周期键
     * @param effectiveFromMs 周期生效起点
     * @param effectiveToMs   周期生效终点（不含）
     * @param action          处置
     * @param reason          人可读原因（{@code PUBLISHED} 时为 {@code "ok"}）
     * @param snapshotVersion 相关版本号（{@code PUBLISHED}/{@code ALREADY_PUBLISHED} 时为实际版本，
     *                        其余为 0）
     * @param overdue         本轮结束时是否已过准备截止（过了仍没有版本 = 要告警）
     */
    public record PeriodDecision(String periodKey, long effectiveFromMs, long effectiveToMs, Action action,
                                 String reason, long snapshotVersion, boolean overdue) {

        public PeriodDecision {
            Objects.requireNonNull(periodKey, "periodKey");
            Objects.requireNonNull(action, "action");
            Objects.requireNonNull(reason, "reason");
        }
    }

    /** 本轮是否发布了任何新版本。 */
    public boolean publishedAnything() {
        for (PeriodDecision decision : decisions) {
            if (decision.action() == Action.PUBLISHED) {
                return true;
            }
        }
        return false;
    }

    /**
     * 需要告警的项：<b>已过准备截止，却仍然没有可用版本</b>（{@code NO_RULE} / {@code FAILED} / {@code CONFLICT}）。
     *
     * <p>{@code NOT_DUE} 与 {@code ALREADY_PUBLISHED} 不算告警 —— 前者还没到时间，后者已经好了。
     * {@code NOT_SCHEDULED} 也不算：<b>这一期不开是合法状态</b>（2026-11-04 用户确认），
     * 把它报成告警只会制造噪声，最后把真故障淹掉。
     */
    public List<PeriodDecision> alerts() {
        List<PeriodDecision> alerts = new ArrayList<>();
        for (PeriodDecision decision : decisions) {
            if (!decision.overdue()) {
                continue;
            }
            switch (decision.action()) {
                case NO_RULE, FAILED, CONFLICT -> alerts.add(decision);
                default -> {
                    // PUBLISHED / ALREADY_PUBLISHED：已过截止但版本已经有了，不是告警；
                    // NOT_SCHEDULED：这一期本来就不开（合法），不是告警；
                    // NOT_DUE：已过截止却还没到允许发布时刻，只可能是配置矛盾（prepareBy > leadTime），
                    // 那种配置在 PublicationSchedule 构造时就被拒绝了。
                }
            }
        }
        return List.copyOf(alerts);
    }

    /** 一行摘要（写日志用）：把「发布了什么 / 跳过了什么 / 有没有告警」压成一句。 */
    public String summary() {
        StringBuilder text = new StringBuilder("tick@").append(nowMs).append("：");
        for (int i = 0; i < decisions.size(); i++) {
            PeriodDecision decision = decisions.get(i);
            if (i > 0) {
                text.append("；");
            }
            text.append(decision.periodKey()).append(' ').append(decision.action());
            if (decision.snapshotVersion() > 0) {
                text.append(" v").append(decision.snapshotVersion());
            }
        }
        List<PeriodDecision> alerts = alerts();
        if (!alerts.isEmpty()) {
            text.append("；告警 ").append(alerts.size()).append(" 项");
        }
        return text.toString();
    }
}