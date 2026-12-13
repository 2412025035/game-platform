package com.zyd.game.crossserver;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import com.zyd.game.misc.warzone.WarZone;
import com.zyd.game.misc.warzone.WarZoneSnapshot;
import com.zyd.game.misc.warzone.placement.CrossNodeInfo;
import com.zyd.game.misc.warzone.placement.LeaseGrant;
import com.zyd.game.misc.warzone.placement.ShardKey;
import com.zyd.game.misc.warzone.placement.ShardLease;
import com.zyd.game.rpc.warzone.PlacementControlClient;
import com.zyd.game.rpc.warzone.PlacementQueryClient;
import com.zyd.game.rpc.warzone.WarZoneQueryClient;

/**
 * 控制面的<b>peer 实现</b>：把 {@link CrossShardCoordinator.ControlPort} 接到 gRPC 客户端上。
 *
 * <p><b>为什么 {@code assignmentsOf} 要两次查询</b>：租约只回答「哪一组归你」，
 * 创建单元还需要「这一组有哪些服」；后者属于内层战区快照（{@code warzone}），
 * 前者属于外层承载（{@code placement}）。控制面同时持有两者，由本类拼成一份完整指派，
 * 宿主就不必自己对齐两个版本号。
 *
 * <p><b>失败语义</b>：任一查询失败都会抛 —— 调用方（bootstrap / 续租）必须把它当成
 * 「这一轮没拿到结论」并保留旧状态，而不是当成「没有分片」。
 */
final class PeerControlPort implements CrossShardCoordinator.ControlPort {

    private final PlacementControlClient control;

    private final PlacementQueryClient placementQuery;

    private final WarZoneQueryClient warZoneQuery;

    PeerControlPort(PlacementControlClient control, PlacementQueryClient placementQuery,
                    WarZoneQueryClient warZoneQuery) {
        this.control = Objects.requireNonNull(control, "control");
        this.placementQuery = Objects.requireNonNull(placementQuery, "placementQuery");
        this.warZoneQuery = Objects.requireNonNull(warZoneQuery, "warZoneQuery");
    }

    @Override
    public CrossNodeInfo register(CrossNodeInfo self) {
        return control.register(self);
    }

    @Override
    public List<LeaseGrant> renew(String nodeId, long generation, List<ShardKey> shards, long nowMs) {
        // nowMs 由宿主决定；协议不带它（控制面用自己的时钟判过期），传下去只用于本地对齐。
        return control.renew(nodeId, generation, shards, 0L);
    }

    @Override
    public List<CrossShardCoordinator.ShardAssignment> assignmentsOf(String nodeId) {
        List<ShardLease> leases = placementQuery.activeShards(nodeId);
        List<CrossShardCoordinator.ShardAssignment> assignments = new ArrayList<>(leases.size());
        for (ShardLease lease : leases) {
            assignments.add(new CrossShardCoordinator.ShardAssignment(lease, zoneIdsOf(lease)));
        }
        return List.copyOf(assignments);
    }

    @Override
    public Optional<Long> reportFlushed(ShardKey key, long ownerEpoch, String stateDigest) {
        return control.reportFlushed(key, ownerEpoch, stateDigest);
    }

    @Override
    public Optional<String> revertHandoff(ShardKey key, long ownerEpoch, String nodeId, String reason) {
        PlacementControlClient.RevertResult result = control.revertHandoff(key, ownerEpoch, nodeId, reason);
        return result.accepted() ? Optional.of(result.ownerNodeId()) : Optional.empty();
    }

    @Override
    public List<CrossNodeInfo> nodeDirectory() {
        // 空池 = 全部：启动自检要找的就是「本节点」这一行，不能因为它在别的池里就漏掉。
        return placementQuery.nodeDirectory("");
    }

    private List<Integer> zoneIdsOf(ShardLease lease) {
        WarZoneQueryClient.SnapshotReply reply = warZoneQuery.snapshotOfVersion(lease.purpose(),
                lease.snapshotVersion());
        if (!reply.ok() || reply.snapshot() == null) {
            throw new IllegalStateException("取不到战区快照 " + lease.purpose() + "@v" + lease.snapshotVersion()
                    + "：无法确定第 " + lease.groupIndex() + " 组的成员区服（状态 " + reply.status() + "，"
                    + reply.message() + "）");
        }
        WarZoneSnapshot snapshot = reply.snapshot();
        for (WarZone warZone : snapshot.warZones()) {
            if (warZone.ref().groupIndex() == lease.groupIndex()) {
                return warZone.zoneIds();
            }
        }
        throw new IllegalStateException("战区快照 " + lease.purpose() + "@v" + lease.snapshotVersion()
                + " 里没有第 " + lease.groupIndex() + " 组：承载方案与战区快照对不上，不能装载");
    }
}
