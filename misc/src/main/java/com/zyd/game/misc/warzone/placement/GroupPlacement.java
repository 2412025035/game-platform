package com.zyd.game.misc.warzone.placement;

import java.util.Objects;

/**
 * 一个逻辑战区的<b>承载归属</b>：组号 + 承载节点 + 代次。
 *
 * <p><b>{@code ownerEpoch} 是防脑裂的栅栏令牌</b>，不是版本号也不是时间戳：
 * 每次所有权变化（切换节点、同节点重新取得租约）都必须严格 +1。
 * 写入侧用它做条件更新（{@code WHERE OwnerEpoch <= ?}），迟到的旧主写包会被数据库拒绝。
 *
 * <p>它<b>不是</b>「发布版本」：{@code placementVersion} 描述「第几次承载方案」，
 * {@code ownerEpoch} 描述「这个组第几次换主」。一次方案发布可能让多个组的 epoch 各自 +1。
 *
 * @param groupIndex  逻辑战区的组号（必须非负）
 * @param ownerNodeId 承载节点 id（必须非空）
 * @param ownerEpoch  代次（必须为正；首次承载为 1）
 */
public record GroupPlacement(int groupIndex, String ownerNodeId, long ownerEpoch) {

    public GroupPlacement {
        Objects.requireNonNull(ownerNodeId, "ownerNodeId");
        if (groupIndex < 0) {
            throw new IllegalArgumentException("groupIndex 不能为负：" + groupIndex);
        }
        if (ownerNodeId.isBlank()) {
            throw new IllegalArgumentException("ownerNodeId 不能为空（groupIndex=" + groupIndex + "）");
        }
        if (ownerEpoch <= 0) {
            throw new IllegalArgumentException("ownerEpoch 必须为正：" + ownerEpoch + "（groupIndex="
                    + groupIndex + "）");
        }
    }
}
