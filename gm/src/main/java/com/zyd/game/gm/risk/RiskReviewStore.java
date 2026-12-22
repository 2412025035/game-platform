package com.zyd.game.gm.risk;

import java.util.List;
import java.util.Optional;

/**
 * 审核队列的存储（{@code platform_gm.risk_review}）。
 *
 * <p><b>并发</b>：实现必须线程安全（{@link com.zyd.game.jdbc.Jdbc} 无状态）。
 * <b>处理是条件更新</b>：{@link #decide} 只在仍是 {@code PENDING} 时成功，
 * 两个 GM 同时处理同一条时只有一个赢家（另一个得到 {@code false}，应当提示「已被处理」）。
 */
public interface RiskReviewStore {

    /** 写一条新线索，返回带 id 的行。 */
    RiskReview insert(RiskReview.NewReview review);

    /** 按 id 查一条。 */
    Optional<RiskReview> find(long reviewId);

    /**
     * 分页查询。
     *
     * @param status 状态过滤；{@code null} = 全部
     * @param entityType 实体类型过滤；{@code null} = 全部
     * @param entityId   实体 id 过滤；{@code null} = 全部
     * @param limit      最多几条
     * @return 最新的在前
     */
    List<RiskReview> query(RiskReview.Status status, EntityType entityType, String entityId, int limit);

    /**
     * 处理一条（条件更新：只有仍待处理时生效）。
     *
     * @return {@code true} = 本次更新成功；{@code false} = 已被别人处理
     */
    boolean decide(long reviewId, RiskReview.Status status, String decidedBy, String decision,
                   long decidedAtMs);

    /** 待处理条数（概览用）。 */
    long countPending();

    /**
     * 时间窗内的计数（看板用）。
     *
     * @param sinceMs 起点（含）
     * @return 进入队列与已处理的条数
     */
    Counts countsSince(long sinceMs);

    /**
     * 时间窗内的分布（看板用）：按档位与来源拆分。
     *
     * <p>默认返回空分布：只实现最小接口的假实现不受影响，看板在该部署下显示「无分布」。
     *
     * @param sinceMs 起点（含）
     * @return 按档位 / 来源的计数
     */
    default Breakdown breakdownSince(long sinceMs) {
        return Breakdown.EMPTY;
    }

    /**
     * 时间窗内的分布。
     *
     * @param byLevel  按档位（{@code L0..L6}）计数
     * @param bySource 按来源（{@code decision-plane} / {@code manual} / …）计数
     * @param byGroup  按灰度/规则分组计数（看板按组分布）
     */
    record Breakdown(java.util.Map<String, Long> byLevel, java.util.Map<String, Long> bySource,
                     java.util.Map<String, Long> byGroup) {

        public static final Breakdown EMPTY = new Breakdown(java.util.Map.of(), java.util.Map.of());

        public Breakdown(java.util.Map<String, Long> byLevel, java.util.Map<String, Long> bySource) {
            this(byLevel, bySource, java.util.Map.of());
        }

        public Breakdown {
            byLevel = byLevel == null ? java.util.Map.of() : byLevel;
            bySource = bySource == null ? java.util.Map.of() : bySource;
            byGroup = byGroup == null ? java.util.Map.of() : byGroup;
        }
    }

    /**
     * 时间窗内的计数。
     *
     * @param queued   进入队列的条数
     * @param decided  已处理的条数
     * @param pending  当前仍待处理的条数（不受窗口影响）
     * @param byStatus 已处理的按终态拆分（APPROVED / BANNED / DISMISSED）
     */
    record Counts(long queued, long decided, long pending, java.util.Map<String, Long> byStatus) {
    }
}
