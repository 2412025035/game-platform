package com.zyd.game.risk;

import java.util.List;

/**
 * <b>一个玩家的聚合事实</b>：评分只看这些计数，不看任何业务内容。
 *
 * @param userId      玩家 id
 * @param total       窗口内参与跟踪的指令总数
 * @param throttled   其中被限频的
 * @param gateRejected 其中被门禁拒绝的
 * @param maxRepeat   同一指令连续「间隔几乎相同」的最长次数（周期性，脚本特征）
 * @param minIntervalMs 窗口内最小的非负间隔；没有样本时为 -1
 */
public record RiskFacts(long userId, long total, long throttled, long gateRejected,
                        int maxRepeat, long minIntervalMs) {

    public RiskFacts {
        if (userId <= 0) {
            throw new IllegalArgumentException("userId 必须为正：" + userId);
        }
        if (total < 0 || throttled < 0 || gateRejected < 0 || maxRepeat < 0) {
            throw new IllegalArgumentException("计数不能为负");
        }
    }

    /** 没有事实的空聚合（不在窗口里的玩家）。 */
    public static RiskFacts empty(long userId) {
        return new RiskFacts(userId, 0, 0, 0, 0, -1);
    }
}
