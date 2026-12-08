package com.zyd.game.misc.warzone.placement;

import java.util.List;
import java.util.Objects;

/**
 * 一个玩法用途（{@code purpose}）的<b>承载分片策略</b>：默认全自动，可选局部固定。
 *
 * <p><b>为什么默认值代表「无感」</b>：只填 {@code nodePool} 与容量上限，不写任何节点名，
 * 就能让一批活动自动铺到池内机器上；扩容只需把新机器注册进池，下一期自动承接。
 * 要指定时再往 {@link #pinOverrides} 里加一条 —— 这条路径与「全自动」共用同一个计算器，
 * 不会出现「自动一套、手工另一套」。
 *
 * <p><b>{@code maxZonesPerNode} 与 {@code maxGroupsPerNode} 可以同时为 0</b>，那表示不设上限，
 * 结果就是「全自动均衡」。设上限是为了让「一台机器最多扛多少服」成为可配置事实，
 * 而不是靠机器什么时候扛不住来发现。
 *
 * <p><b>{@code stickyToPreviousPeriod}</b> 只在 {@link AutoPlacementStrategy#WEIGHTED_BALANCE}
 * 下生效，且是「尽力而为」：优先沿用上期归属，但不得突破容量上限。
 * {@link AutoPlacementStrategy#CONTIGUOUS_PACK} 本身就按组号顺序确定落点，不需要粘滞。
 *
 * @param purpose              用途（必须与战区快照的 purpose 一致）
 * @param policyVersion        策略版本（进摘要；改策略内容必须换版本号）
 * @param nodePool             主资源池（例如 {@code default} / {@code core}）
 * @param standbyPool          备用资源池；空串表示「在同一个池里找备」
 * @param autoStrategy         自动分片模式
 * @param maxZonesPerNode      每台节点最多承载的区服数；{@code 0} = 不限
 * @param maxGroupsPerNode     每台节点最多承载的逻辑战区数；{@code 0} = 不限
 * @param stickyToPreviousPeriod 自动均衡时是否尽量沿用上期归属
 * @param pinOverrides         显式指定覆盖（可为空）
 */
public record PlacementPolicy(String purpose, long policyVersion, String nodePool, String standbyPool,
                              AutoPlacementStrategy autoStrategy, int maxZonesPerNode, int maxGroupsPerNode,
                              boolean stickyToPreviousPeriod, List<PinOverride> pinOverrides) {

    public PlacementPolicy {
        Objects.requireNonNull(purpose, "purpose");
        Objects.requireNonNull(nodePool, "nodePool");
        Objects.requireNonNull(standbyPool, "standbyPool");
        Objects.requireNonNull(autoStrategy, "autoStrategy");
        Objects.requireNonNull(pinOverrides, "pinOverrides");
        if (purpose.isBlank()) {
            throw new IllegalArgumentException("purpose 不能为空");
        }
        if (policyVersion <= 0) {
            throw new IllegalArgumentException("policyVersion 必须为正：" + policyVersion);
        }
        if (nodePool.isBlank()) {
            throw new IllegalArgumentException("nodePool 不能为空（purpose=" + purpose + "）");
        }
        if (maxZonesPerNode < 0) {
            throw new IllegalArgumentException("maxZonesPerNode 不能为负：" + maxZonesPerNode);
        }
        if (maxGroupsPerNode < 0) {
            throw new IllegalArgumentException("maxGroupsPerNode 不能为负：" + maxGroupsPerNode);
        }
        for (PinOverride pin : pinOverrides) {
            Objects.requireNonNull(pin, "pinOverrides 元素");
        }
        pinOverrides = List.copyOf(pinOverrides);
    }

    /** 是否配置了显式指定（无指定即 100% 自动分片）。 */
    public boolean hasPins() {
        return !pinOverrides.isEmpty();
    }
}
