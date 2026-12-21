package com.zyd.game.gm.risk;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import com.zyd.game.risk.RiskPolicy;

/**
 * <b>决策面的一轮</b>：取证据 → 评估 → 规划 → 执行。
 *
 * <p>这是一个普通的 {@link Runnable}：调度（多久跑一次）由 {@link GmRiskConfig} 决定，
 * 用例直接调 {@link #runOnce(List, long)} 断言，不依赖线程与时钟。
 *
 * <h2>为什么证据是拉取的</h2>
 * 现在没有统一的信号聚合器：证据来源是一个 {@link Supplier}（默认空）。
 * 将来游戏服 / 登录服把信号写进 Redis 后，换一个读取器即可，规则与执行层不变。
 *
 * <h2>规则可扩展</h2>
 * 评估由 {@link RiskRuleSet} 完成：内核默认规则 + 部署方注册的规则，最终档位取最大值。
 * 阈值来自 {@link RiskPolicy}（每款游戏一份）。
 *
 * <h2>失败语义</h2>
 * 整轮异常只记录，不抛出（调度线程要能继续跑下一轮）；单条失败由
 * {@link RiskDecisionService} 收集在报告里。
 *
 * <p><b>并发</b>：调度线程单次执行；协作者均线程安全。
 */
public final class RiskDecisionJob implements Runnable {

    /** 默认周期：20 秒（P3 给的范围 10~30 秒）。 */
    public static final long DEFAULT_PERIOD_SECONDS = 20L;

    private final Supplier<List<RiskEvidence>> evidenceSource;

    private final RiskRuleSet ruleSet;

    private final RiskPolicy policy;

    private final RiskDecisionService service;

    private final RiskSnapshotSink snapshotSink;

    private final LongSupplier clock;

    /**
     * @param evidenceSource 证据来源（每轮取一次）
     * @param ruleSet        规则集（非空）
     * @param policy         策略（可空 = 默认）
     * @param service        执行层
     * @param clock          时钟（可空 = 系统时钟）
     */
    public RiskDecisionJob(Supplier<List<RiskEvidence>> evidenceSource, RiskRuleSet ruleSet,
                           RiskPolicy policy, RiskDecisionService service, LongSupplier clock) {
        this(evidenceSource, ruleSet, policy, service, RiskSnapshotSink.NONE, clock);
    }

    /**
     * @param snapshotSink 快照发布端口（可空 = 不发布）
     */
    public RiskDecisionJob(Supplier<List<RiskEvidence>> evidenceSource, RiskRuleSet ruleSet,
                           RiskPolicy policy, RiskDecisionService service,
                           RiskSnapshotSink snapshotSink, LongSupplier clock) {
        this.evidenceSource = Objects.requireNonNull(evidenceSource, "evidenceSource");
        this.ruleSet = Objects.requireNonNull(ruleSet, "ruleSet");
        this.policy = policy == null ? RiskPolicy.defaults() : policy;
        this.service = Objects.requireNonNull(service, "service");
        this.snapshotSink = snapshotSink == null ? RiskSnapshotSink.NONE : snapshotSink;
        this.clock = clock == null ? System::currentTimeMillis : clock;
    }

    @Override
    public void run() {
        try {
            List<RiskEvidence> evidence = evidenceSource.get();
            if (evidence == null || evidence.isEmpty()) {
                return;
            }
            runOnce(evidence, clock.getAsLong());
        } catch (RuntimeException e) {
            // 附加能力：一轮失败下一轮照常，不影响任何玩家请求。
            org.slf4j.LoggerFactory.getLogger(RiskDecisionJob.class)
                    .warn("<RiskDecision> 本轮失败（下一轮继续）：{}", e.getMessage());
        }
    }

    /**
     * 跑一轮（用例入口）。
     *
     * @param evidence 证据
     * @param nowMs    当前时刻
     * @return 本轮结论与执行结果
     */
    public Round runOnce(List<RiskEvidence> evidence, long nowMs) {
        List<RiskDecision> decisions = new ArrayList<>(evidence.size());
        for (RiskEvidence item : evidence) {
            RiskRuleSet.Verdict verdict = ruleSet.evaluate(item, policy);
            decisions.add(new RiskDecision(item.entityType(), item.entityId(), verdict.level(),
                    verdict.reasons(), RiskDecisionRules.suggestedAction(verdict.level()),
                    item.summary()));
        }
        List<RiskDecisionPlanner.Effect> effects = RiskDecisionPlanner.plan(decisions);
        RiskDecisionService.Report report = service.apply(effects, nowMs);
        // 快照是运行期投影：失败只记录，不影响本轮已落库的结论（下一轮重发）。
        try {
            snapshotSink.publish(decisions, nowMs);
        } catch (RuntimeException e) {
            org.slf4j.LoggerFactory.getLogger(RiskDecisionJob.class)
                    .warn("<RiskDecision> 快照发布失败（下一轮重发）：{}", e.getMessage());
        }
        return new Round(decisions, report);
    }

    /**
     * 一轮的结果。
     *
     * @param decisions 每个实体的结论（含 L0）
     * @param report    执行结果
     */
    public record Round(List<RiskDecision> decisions, RiskDecisionService.Report report) {

        public Round {
            decisions = decisions == null ? List.of() : List.copyOf(decisions);
        }

        /** 需要送审的结论数。 */
        public long reviewCount() {
            return decisions.stream().filter(RiskDecision::needsReview).count();
        }
    }
}
