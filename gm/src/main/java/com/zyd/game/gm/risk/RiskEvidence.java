package com.zyd.game.gm.risk;

import java.util.List;

/**
 * <b>决策面看到的实体证据</b>：一个实体在某段时间里被数到的信号。
 *
 * <p>只有计数，没有任何业务内容（沿用 {@code RiskFacts} 的隐私口径）。来源可以是任意的：
 * 现在由 GM 手工录入 / 内部接口提交，将来游戏服、登录服把信号推到 Redis 后，
 * 由决策面的读取器聚合成同一结构，规则一行都不用改。
 *
 * @param entityType   实体类型
 * @param entityId     实体 id（已规范化）
 * @param accountCount 关联账号数（设备 / IP 维度；账号 / 玩家维度填 0）
 * @param loginFailures 登录失败次数
 * @param throttleHits 被限频次数
 * @param gateRejects  门禁拒绝次数
 * @param commandTotal 指令总数
 * @param maxRepeat    周期连击（同一指令间隔几乎相同的连续次数）
 * @param minIntervalMs 最小间隔；没有样本为 -1
 * @param trustTier    信任档位（{@code BASIC} / {@code TRUSTED}）；未知为 {@code BASIC}
 */
public record RiskEvidence(EntityType entityType, String entityId, long accountCount,
                           long loginFailures, long throttleHits, long gateRejects,
                           long commandTotal, int maxRepeat, long minIntervalMs,
                           TrustTier trustTier) {

    public RiskEvidence {
        if (entityType == null) {
            throw new IllegalArgumentException("entityType 不能为空");
        }
        entityId = entityType.normalizeId(entityId);
        if (accountCount < 0 || loginFailures < 0 || throttleHits < 0 || gateRejects < 0
                || commandTotal < 0 || maxRepeat < 0) {
            throw new IllegalArgumentException("计数不能为负");
        }
        trustTier = trustTier == null ? TrustTier.BASIC : trustTier;
    }

    /** 什么都没有的实体（不产生任何结论）。 */
    public static RiskEvidence empty(EntityType type, String id) {
        return new RiskEvidence(type, id, 0, 0, 0, 0, 0, 0, -1, TrustTier.BASIC);
    }

    /**
     * 证据摘要：写进审核队列的 {@code Signals} 与处置流水的 {@code Evidence}。
     *
     * <p>只放计数与档位，不放 id 之外的任何内容（id 本来就要显示）。
     */
    public String summary() {
        return "accounts=" + accountCount + " loginFail=" + loginFailures
                + " throttled=" + throttleHits + " gateRejected=" + gateRejects
                + " commands=" + commandTotal + " maxRepeat=" + maxRepeat
                + " minInterval=" + minIntervalMs + " trust=" + trustTier.name();
    }

    /** 证据里所有非零计数（日志与用例断言用，便于一眼看出是哪条规则有输入）。 */
    public List<String> nonZero() {
        List<String> parts = new java.util.ArrayList<>(4);
        if (accountCount > 0) {
            parts.add("accounts=" + accountCount);
        }
        if (loginFailures > 0) {
            parts.add("loginFail=" + loginFailures);
        }
        if (throttleHits > 0) {
            parts.add("throttled=" + throttleHits);
        }
        if (gateRejects > 0) {
            parts.add("gateRejected=" + gateRejects);
        }
        if (maxRepeat > 0) {
            parts.add("maxRepeat=" + maxRepeat);
        }
        return parts;
    }
}
