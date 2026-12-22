package com.zyd.game.gm.risk;

import java.util.List;

/**
 * 处置流水的存储（{@code platform_gm.risk_action}）。
 *
 * <p>只增不改：没有 UPDATE / DELETE。
 */
public interface RiskActionStore {

    /** 追加一条，返回带 id 的行。 */
    RiskActionRecord append(RiskActionRecord.NewAction action);

    /**
     * 查一个实体的处置历史。
     *
     * @param limit 最多几条
     * @return 最新的在前
     */
    List<RiskActionRecord> findByEntity(EntityType entityType, String entityId, int limit);

    /** 最近的全部处置（概览 / 审计对账用）。 */
    List<RiskActionRecord> recent(int limit);

    /**
     * 时间窗内按动作计数（看板用）。
     *
     * @param sinceMs 起点（含）
     * @return 动作名 → 条数（没有的动作不出现）
     */
    java.util.Map<String, Long> countsByActionSince(long sinceMs);

    /**
     * 时间窗内按「分组 + 动作」计数（看板按组统计拒绝数用）。
     *
     * <p>默认返回空表：测试桩 / 未升级的实现不影响旧调用，真实 JDBC 实现覆盖本方法。
     *
     * @return 分组 → 动作 → 条数；没有记录的不出现
     */
    default java.util.Map<String, java.util.Map<String, Long>> countsByGroupAndActionSince(long sinceMs) {
        return java.util.Map.of();
    }
}
