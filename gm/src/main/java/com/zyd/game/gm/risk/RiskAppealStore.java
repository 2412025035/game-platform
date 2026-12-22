package com.zyd.game.gm.risk;

import java.util.List;
import java.util.Optional;

/**
 * 申诉的存储（{@code platform_gm.risk_appeal}）。
 *
 * <p><b>并发</b>：实现必须线程安全（{@link com.zyd.game.jdbc.Jdbc} 无状态）。
 * <b>处理是条件更新</b>：{@link #decide} 只在仍是 {@code PENDING} 时成功，
 * 两个 GM 同时处理同一条申诉时只有一个赢家。
 */
public interface RiskAppealStore {

    /** 写一条新申诉，返回带 id 的行。 */
    RiskAppeal insert(RiskAppeal.NewAppeal appeal);

    /** 按 id 查一条。 */
    Optional<RiskAppeal> find(long appealId);

    /**
     * 分页查询（最新的在前）。
     *
     * @param status 状态过滤；{@code null} = 全部
     * @param entityType 实体类型过滤；{@code null} = 全部
     * @param entityId   实体 id 过滤；{@code null} = 全部
     * @param limit      最多几条（1..500）
     */
    List<RiskAppeal> query(RiskAppeal.Status status, EntityType entityType, String entityId, int limit);

    /**
     * 处理一条（条件更新：只有仍待处理时生效）。
     *
     * @param status       终态（ACCEPTED / REJECTED）
     * @param handleResult 处理结论
     * @param operator     处理人
     * @param decidedAtMs  处理时刻
     * @return {@code true} = 本次更新成功；{@code false} = 已被别人处理
     */
    boolean decide(long appealId, RiskAppeal.Status status, String handleResult, String operator,
                   long decidedAtMs);

    /** 待处理条数（概览用）。 */
    long countPending();

    /**
     * 时间窗内的计数（看板用）。
     *
     * @param sinceMs 起点（含）
     * @return 进入窗口与已处理的条数
     */
    Counts countsSince(long sinceMs);

    /**
     * 时间窗内的计数。
     *
     * @param queued   窗口内提交的条数
     * @param decided  窗口内处理的条数
     * @param pending  当前仍待处理的条数（不受窗口影响）
     * @param byStatus 已处理的按终态拆分（ACCEPTED / REJECTED）
     * @param byGroup  按灰度/规则分组展开的计数：每组 → 状态 → 条数（看板按组统计误伤申诉数）
     */
    record Counts(long queued, long decided, long pending, java.util.Map<String, Long> byStatus,
                  java.util.Map<String, java.util.Map<String, Long>> byGroup) {

        public Counts(long queued, long decided, long pending, java.util.Map<String, Long> byStatus) {
            this(queued, decided, pending, byStatus, java.util.Map.of());
        }
    }
}
