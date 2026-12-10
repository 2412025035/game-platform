package com.zyd.game.gm.warzone;

import java.util.List;

/**
 * GM 工作台的写请求体。
 *
 * <p><b>为什么 {@code reason} 是必填</b>：发布与切主都会进不可变的发布记录 / 租约，
 * 而这两类操作最难在事后分清「计划内维护」与「误操作」。来源（operator）由认证会话产生，
 * 不接受请求体里的身份。
 */
public final class GmWarZoneRequests {

    private GmWarZoneRequests() {
    }

    /**
     * 发布承载方案。
     *
     * @param snapshotVersion  绑定的战区版本（必须已发布）
     * @param policyVersion    本次依据的策略版本（进摘要；策略内容改了必须 +1）
     * @param expectedRevision 乐观锁：调用方读到的当前修订号
     * @param force            {@code true} = 显式强改（期内搬组）；必须同时给 reason
     * @param reason           变更说明（进审计与发布记录）
     * @param groups           每个逻辑战区的归属（整组指派，不可拆）
     */
    public record PublishPlacement(long snapshotVersion, long policyVersion, long expectedRevision, boolean force,
                                   String reason, List<PlacementGroup> groups) {

        public record PlacementGroup(int groupIndex, String ownerNodeId, long ownerEpoch) {
        }
    }

    /**
     * 手工切主。
     *
     * @param expectedEpoch 乐观锁：页面上看到的当前代次
     * @param targetNodeId  目标节点
     * @param force         {@code true} = 应急强切（不等原主刷库；仍要求 expectedEpoch）
     * @param reason        为什么要切（进审计与租约记录）
     */
    public record Switchover(long expectedEpoch, String targetNodeId, boolean force, String reason) {
    }
}
