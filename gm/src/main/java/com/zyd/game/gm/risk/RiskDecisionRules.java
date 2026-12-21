package com.zyd.game.gm.risk;

import java.util.ArrayList;
import java.util.List;

/**
 * <b>决策规则（纯计算）</b>：把 {@link RiskEvidence} 换算成 {@link RiskDecision}。
 *
 * <h2>分级原则</h2>
 * 沿用平台上「先轻后重」的约定：证据只能自动推到 L5（送审），
 * <b>L6（封禁）永远不自动产生</b>，必须由人处理审核线索。误封一个正常玩家的代价
 * 远高于让一个脚本多跑几小时。
 *
 * <h2>为什么规则是「阈值 + 命中名」而不是可配置脚本</h2>
 * 阈值全部来自构造参数（组合根按运营参数给），命中名只进日志与证据，
 * 不下发客户端：告诉脚本作者哪条命中等于教他绕过。
 *
 * <h2>信任档位的作用</h2>
 * {@link TrustTier#TRUSTED} 只降低一档（不取消）：可信账号仍有证据时要记录，
 * 只是不立刻限制功能。设备账号数超限不因「可信」被豁免，但也不直接封禁。
 *
 * <p><b>并发</b>：不可变，纯函数。
 */
public final class RiskDecisionRules {

    /**
     * 各规则的阈值。
     *
     * @param accountsForL5 单设备/单 IP 关联账号数达到它 → L5（工作室车队的典型形态）
     * @param loginFailuresForL4 登录失败达到它 → L4（撞库/试口令）
     * @param throttleHitsForL4  限频命中达到它 → L4
     * @param gateRejectsForL4   门禁拒绝达到它 → L4
     * @param maxRepeatForL5     周期连击达到它 → L5（几乎可以确定是脚本）
     * @param minIntervalMsForL4 最小间隔不超过它 → L4（人类做不到的连发）
     */
    public record Thresholds(long accountsForL5, long loginFailuresForL4, long throttleHitsForL4,
                             long gateRejectsForL4, int maxRepeatForL5, long minIntervalMsForL4) {

        /** 保守默认：宁可漏判（交给人看），也不要凭一点噪声就送审。 */
        public static final Thresholds DEFAULT = new Thresholds(10, 20, 50, 20, 12, 20);

        public Thresholds {
            if (accountsForL5 <= 0 || loginFailuresForL4 <= 0 || throttleHitsForL4 <= 0
                    || gateRejectsForL4 <= 0 || maxRepeatForL5 <= 0 || minIntervalMsForL4 < 0) {
                throw new IllegalArgumentException("阈值必须为正（minIntervalMsForL4 可为 0）");
            }
        }
    }

    private final Thresholds thresholds;

    public RiskDecisionRules(Thresholds thresholds) {
        this.thresholds = thresholds == null ? Thresholds.DEFAULT : thresholds;
    }

    public static RiskDecisionRules defaults() {
        return new RiskDecisionRules(Thresholds.DEFAULT);
    }

    public Thresholds thresholds() {
        return thresholds;
    }

    /**
     * 评估一个实体。
     *
     * @param evidence 证据（非空；空证据会得到「无结论」）
     * @return 档位、命中规则名与建议动作
     */
    public RiskDecision decide(RiskEvidence evidence) {
        if (evidence == null) {
            throw new IllegalArgumentException("evidence 不能为空");
        }
        List<String> hits = new ArrayList<>(4);
        // 从最重开始判断：一条 L5 证据就足够，不需要再叠加 L4 的具体理由。
        boolean l5 = false;
        if (evidence.accountCount() >= thresholds.accountsForL5()) {
            hits.add("accounts>=" + thresholds.accountsForL5());
            l5 = true;
        }
        if (evidence.maxRepeat() >= thresholds.maxRepeatForL5()) {
            hits.add("periodic>=" + thresholds.maxRepeatForL5());
            l5 = true;
        }
        boolean l4 = false;
        if (evidence.minIntervalMs() >= 0 && evidence.minIntervalMs() <= thresholds.minIntervalMsForL4()) {
            hits.add("minInterval<=" + thresholds.minIntervalMsForL4());
            l4 = true;
        }
        if (evidence.loginFailures() >= thresholds.loginFailuresForL4()) {
            hits.add("loginFail>=" + thresholds.loginFailuresForL4());
            l4 = true;
        }
        if (evidence.throttleHits() >= thresholds.throttleHitsForL4()) {
            hits.add("throttled>=" + thresholds.throttleHitsForL4());
            l4 = true;
        }
        if (evidence.gateRejects() >= thresholds.gateRejectsForL4()) {
            hits.add("gateRejected>=" + thresholds.gateRejectsForL4());
            l4 = true;
        }

        RiskLevel level;
        if (l5) {
            level = evidence.trustTier() == TrustTier.TRUSTED ? RiskLevel.L4 : RiskLevel.L5;
        } else if (l4) {
            level = evidence.trustTier() == TrustTier.TRUSTED ? RiskLevel.L3 : RiskLevel.L4;
        } else {
            level = RiskLevel.L0;
            hits.clear();
        }
        return new RiskDecision(evidence.entityType(), evidence.entityId(), level, hits,
                suggestedAction(level), evidence.summary());
    }

    /** 档位 → 建议动作（决策面只建议，执行由人/执行面决定）。 */
    static RiskActionType suggestedAction(RiskLevel level) {
        return switch (level) {
            case L0 -> null;
            case L1, L2 -> RiskActionType.OBSERVE;
            case L3 -> RiskActionType.RESTRICT;
            case L4 -> RiskActionType.CHALLENGE;
            // L5 是规则能产出的最高档：封禁（L6）永远由人处理线索后决定。
            case L5 -> RiskActionType.REVIEW;
        };
    }
}
