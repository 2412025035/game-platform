package com.zyd.game.gm.risk;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * <b>决策面的执行层</b>：把 {@link RiskDecisionPlanner.Effect} 落到权威表。
 *
 * <p>效果只有两种：L5 写审核线索（{@code source=decision-plane}），L1..L4 写观察处置。
 * 两者都复用审核台已有的存储，所以「自动入队」和「手工登记」进的是同一个队列、
 * 同一份证据，处理流程完全一致。
 *
 * <p><b>冷却去重</b>：同一个去重键在 {@link DecisionCooldown} 的冷却期内只执行一次
 * （每 10~30 秒一轮，没有它队列会被同一个结论刷满）。
 *
 * <p><b>逐条独立</b>：某一条写库失败不阻止后面的，失败会收集在返回结果里，
 * 下一轮会再试（冷却只在成功后占用）。决策面是附加能力，一轮失败不影响玩家。
 *
 * <p><b>并发</b>：存储实现线程安全；本类无状态（冷却器自带锁）。
 */
public final class RiskDecisionService {

    private final RiskReviewStore reviews;

    private final RiskActionStore actions;

    private final DecisionCooldown cooldown;

    private final RiskActionHandler handler;

    public RiskDecisionService(RiskReviewStore reviews, RiskActionStore actions,
                               DecisionCooldown cooldown) {
        this(reviews, actions, cooldown, RiskActionHandler.NONE);
    }

    /**
     * @param handler 动作执行端；{@link RiskActionHandler#NONE} = 只记流水
     */
    public RiskDecisionService(RiskReviewStore reviews, RiskActionStore actions,
                               DecisionCooldown cooldown, RiskActionHandler handler) {
        this(reviews, actions, cooldown, handler, RiskGroup.DEFAULT);
    }

    /**
     * @param handler 动作执行端；{@link RiskActionHandler#NONE} = 只记流水
     * @param group   决策面所属灰度/规则分组（写进流水，供看板按组统计）
     */
    public RiskDecisionService(RiskReviewStore reviews, RiskActionStore actions,
                               DecisionCooldown cooldown, RiskActionHandler handler, RiskGroup group) {
        this.reviews = Objects.requireNonNull(reviews, "reviews");
        this.actions = Objects.requireNonNull(actions, "actions");
        this.cooldown = Objects.requireNonNull(cooldown, "cooldown");
        this.handler = handler == null ? RiskActionHandler.NONE : handler;
        this.group = group == null ? RiskGroup.DEFAULT : group;
    }

    private final RiskGroup group;

    /**
     * 执行一批效果。
     *
     * @param effects 效果（来自 {@link RiskDecisionPlanner#plan}）
     * @param nowMs   当前时刻
     * @return 本轮结果
     */
    public Report apply(List<RiskDecisionPlanner.Effect> effects, long nowMs) {
        if (effects == null || effects.isEmpty()) {
            return new Report(0, 0, 0, 0, List.of());
        }
        int queued = 0;
        int observed = 0;
        int skipped = 0;
        int executed = 0;
        List<String> failures = new ArrayList<>();
        for (RiskDecisionPlanner.Effect effect : effects) {
            if (!cooldown.tryAcquire(effect.dedupeKey(), nowMs)) {
                skipped++;
                continue;
            }
            try {
                if (effect.kind() == RiskDecisionPlanner.Effect.Kind.ENQUEUE_REVIEW) {
                    RiskDecision decision = effect.decision();
                    reviews.insert(new RiskReview.NewReview(decision.entityType(), decision.entityId(),
                            decision.levelCode(), effect.reason(), effect.evidence(), "decision-plane",
                            nowMs, group));
                    actions.append(new RiskActionRecord.NewAction(decision.entityType(),
                            decision.entityId(), RiskActionType.REVIEW,
                            "决策面入队：" + effect.reason(), effect.evidence(), "decision-plane",
                            null, nowMs, group));
                    queued++;
                } else {
                    RiskDecision decision = effect.decision();
                    actions.append(new RiskActionRecord.NewAction(decision.entityType(),
                            decision.entityId(), RiskActionType.OBSERVE,
                            "决策面观察（" + decision.level() + "）：" + effect.reason(),
                            effect.evidence(), "decision-plane", null, nowMs, group));
                    observed++;
                }
                // 先落流水，再执行，执行结果补一行（operator=system）。
                if (execute(effect.decision(), nowMs)) {
                    executed++;
                }
            } catch (RuntimeException e) {
                failures.add(effect.decision().entityType().code() + ":"
                        + effect.decision().entityId() + "：" + e.getClass().getSimpleName()
                        + (e.getMessage() == null ? "" : "（" + e.getMessage() + "）"));
            }
        }
        return new Report(queued, observed, skipped, executed, failures);
    }

    /**
     * 调用执行端并补一行结果流水。
     *
     * @return 动作是否实际生效
     */
    private boolean execute(RiskDecision decision, long nowMs) {
        RiskActionType action = decision.suggestedAction();
        if (action == null || !handler.supports().contains(action)) {
            return false;
        }
        ActionResult result;
        try {
            result = handler.apply(new RiskActionRequest(decision.entityType(), decision.entityId(),
                    action, decision.level(), String.join(",", decision.ruleHits()),
                    decision.evidenceSummary(), nowMs));
            if (result == null) {
                result = ActionResult.failed("执行端返回空");
            }
        } catch (RuntimeException e) {
            // 执行是附加副作用：失败不回滚「决定」，只把原因记下来。
            result = ActionResult.failed(e.getClass().getSimpleName()
                    + (e.getMessage() == null ? "" : "（" + e.getMessage() + "）"));
        }
        try {
            actions.append(new RiskActionRecord.NewAction(decision.entityType(), decision.entityId(),
                    action, "执行结果 result=" + truncate(result.resultCode(), 400),
                    truncate(decision.evidenceSummary(), 2000), "system", null, nowMs, group));
        } catch (RuntimeException e) {
            return result.status() == ActionResult.Status.SUCCEEDED;
        }
        return result.status() == ActionResult.Status.SUCCEEDED;
    }

    private static String truncate(String text, int max) {
        if (text == null) {
            return "";
        }
        return text.length() <= max ? text : text.substring(0, max);
    }

    /**
     * 一轮的结果。
     *
     * @param queued   写入审核队列的条数
     * @param observed 写入观察流水的条数
     * @param skipped  冷却期内跳过的条数
     * @param executed 执行端确认生效的条数
     * @param failures 失败明细（实体：异常）
     */
    public record Report(int queued, int observed, int skipped, int executed, List<String> failures) {

        public Report {
            failures = failures == null ? List.of() : List.copyOf(failures);
        }

        /** 是否这一轮什么都没做（L0 或全部冷却）。 */
        public boolean idle() {
            return queued == 0 && observed == 0;
        }
    }
}
