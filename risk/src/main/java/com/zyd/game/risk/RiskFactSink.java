package com.zyd.game.risk;

/**
 * <b>聚合事实的出口</b>：采集器算完间隔后，把「一条已发生的事实」交给它累积。
 *
 * <h2>为什么与落库分开</h2>
 * 落库受采样率影响（普通玩家只留 5%），而聚合必须看<b>全部</b>事实：
 * 采样后的计数会被放大 20 倍、间隔样本会变稀疏。所以本出口在采样判断之前调用，
 * 与 {@link RiskSignalIntervalTracker} 一样属于「每一条都看」的那部分。
 *
 * <h2>约定</h2>
 * 实现必须快速、线程安全、绝不抛异常（调用方会兜住，但那样就丢了一条事实）。
 * 不查库、不查缓存、不拼 SQL。
 */
@FunctionalInterface
public interface RiskFactSink {

    /**
     * 一条事实。
     *
     * @param userId     玩家 id
     * @param cmd        指令字
     * @param intervalMs 与上一条同 (玩家, 指令) 的间隔；首条为 -1
     * @param level      当前档位（可空）
     * @param result     结论
     */
    void onFact(long userId, String cmd, long intervalMs, RiskLevel level, RiskSignalResult result);

    /** 不聚合。 */
    RiskFactSink NONE = (userId, cmd, intervalMs, level, result) -> {
    };
}
