package com.zyd.game.gameserver.zone.placement;

import java.util.Map;

/**
 * <b>合服单元运行期租约的读口</b>：一行一个单元，<b>不按用户</b>。
 *
 * <p>数据来自资源库的 {@code game_unit_lease}（见 {@code db/schema/06-resource.schema.sql}）；
 * 没有行的单元由 {@link LeaseAwarePlacementSource} 回落到 {@code ZoneResource.NodeId} 静态归属。
 *
 * <p><b>加载失败要抛</b>：由 {@link LeaseAwarePlacementSource} 区分「表还没建」与「真的读失败」——
 * 前者回落到静态归属（可逐步接入），后者保留上一份快照并计数。
 *
 * <p><b>并发</b>：实现会被刷新线程调用；返回的 map 归调用方所有，可安全遍历。
 */
interface PlacementLeaseReader {

    /**
     * 一条运行期租约。
     *
     * @param unitId         合服单元 id
     * @param ownerNodeId    当前持有节点；{@code 0} = 无主
     * @param ownerEpoch     栅栏令牌（{@code >= 0}）
     * @param state          状态（未知值按 {@link PlacementState#UNKNOWN} 处理）
     * @param leaseExpireAtMs 到期时刻；{@code Long.MAX_VALUE} = 不设租约
     */
    record LeaseRow(int unitId, int ownerNodeId, long ownerEpoch,
                    PlacementState state, long leaseExpireAtMs) {
    }

    /** 全部租约，按单元 id 索引。 */
    Map<Integer, LeaseRow> loadAll();
}
