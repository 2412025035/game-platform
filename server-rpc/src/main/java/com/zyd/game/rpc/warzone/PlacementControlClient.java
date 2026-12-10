package com.zyd.game.rpc.warzone;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import com.google.protobuf.Descriptors;
import com.google.protobuf.DynamicMessage;
import com.zyd.game.misc.warzone.placement.CrossNodeInfo;
import com.zyd.game.misc.warzone.placement.LeaseDirective;
import com.zyd.game.misc.warzone.placement.LeaseGrant;
import com.zyd.game.misc.warzone.placement.PlacementPlan;
import com.zyd.game.misc.warzone.placement.PlacementPublishResult;
import com.zyd.game.misc.warzone.placement.ShardKey;
import com.zyd.game.misc.warzone.placement.ShardLease;
import com.zyd.game.rpc.core.RpcChannel;

/**
 * 承载分片的<b>控制客户端</b>（跨服宿主与控制面运维工具用）。
 *
 * <p><b>它不重试</b>：续租与切主的重试时机由宿主决定（{@code CrossShardCoordinator} 按租约
 * 剩余时间判断）；在这里自动重试会把「一次超时」变成「两次推进代次」。
 *
 * <p><b>{@code operator} 必填</b>：切主与发布都会进审计，空来源等于让事后追责指向一个不存在的人。
 *
 * <p><b>并发</b>：{@link RpcChannel} 线程安全；本类无状态。创建方负责 {@link #close()}。
 */
public final class PlacementControlClient implements AutoCloseable {

    private final RpcChannel channel;

    private PlacementControlClient(RpcChannel channel) {
        this.channel = channel;
    }

    public static PlacementControlClient connect(String host, int port, long deadlineMs) {
        return new PlacementControlClient(RpcChannel.connect(host, port, deadlineMs));
    }

    /** 注册 / 心跳；返回服务端确认的节点（代次只前进）。 */
    public CrossNodeInfo register(CrossNodeInfo node) {
        Objects.requireNonNull(node, "node");
        Descriptors.Descriptor request = WarZoneProto.registerNodeRequest();
        DynamicMessage response = channel.call(WarZoneMethods.REGISTER_NODE,
                DynamicMessage.newBuilder(request)
                        .setField(WarZoneProto.field(request, "node"), PlacementCodec.toNodeMessage(node))
                        .build());
        Descriptors.Descriptor descriptor = response.getDescriptorForType();
        long generation = (Long) response.getField(WarZoneProto.field(descriptor, "generation"));
        return new CrossNodeInfo(node.nodeId(), node.role(), node.status(), node.nodePools(),
                node.enabledPurposes(), node.weight(), node.host(), node.port(), generation);
    }

    /** 续租一批分片。 */
    public List<LeaseGrant> renew(String nodeId, long generation, List<ShardKey> shards, long leaseTtlMs) {
        Objects.requireNonNull(nodeId, "nodeId");
        Objects.requireNonNull(shards, "shards");
        Descriptors.Descriptor request = WarZoneProto.renewLeasesRequest();
        DynamicMessage.Builder builder = DynamicMessage.newBuilder(request)
                .setField(WarZoneProto.field(request, "node_id"), nodeId)
                .setField(WarZoneProto.field(request, "generation"), generation)
                .setField(WarZoneProto.field(request, "lease_ttl_ms"), leaseTtlMs);
        for (ShardKey key : shards) {
            builder.addRepeatedField(WarZoneProto.field(request, "shard"),
                    PlacementCodec.toShardKeyMessage(key));
        }
        DynamicMessage response = channel.call(WarZoneMethods.RENEW_LEASES, builder.build());
        Descriptors.Descriptor descriptor = response.getDescriptorForType();
        List<LeaseGrant> grants = new ArrayList<>();
        for (Object raw : (List<?>) response.getField(WarZoneProto.field(descriptor, "grant"))) {
            DynamicMessage grantMessage = (DynamicMessage) raw;
            Descriptors.Descriptor grantDescriptor = grantMessage.getDescriptorForType();
            ShardLease lease = PlacementCodec.toLease((DynamicMessage) grantMessage.getField(
                    WarZoneProto.field(grantDescriptor, "lease")));
            boolean granted = (Boolean) grantMessage.getField(WarZoneProto.field(grantDescriptor, "granted"));
            LeaseDirective directive = LeaseDirective.valueOf(((String) grantMessage.getField(
                    WarZoneProto.field(grantDescriptor, "directive"))).trim());
            String reason = (String) grantMessage.getField(WarZoneProto.field(grantDescriptor, "reason"));
            grants.add(new LeaseGrant(lease, granted, directive, reason));
        }
        return List.copyOf(grants);
    }

    /** 上报刷库完成；返回切换后的代次（未切换为空）。 */
    public Optional<Long> reportFlushed(ShardKey key, long ownerEpoch) {
        return reportFlushed(key, ownerEpoch, "");
    }

    /**
     * 上报刷库完成，并带上<b>状态摘要</b>供新主对账。
     *
     * @param stateDigest 原主算出的状态摘要；空串 = 该玩法不支持对账（退化为只靠顺序保证）
     */
    public Optional<Long> reportFlushed(ShardKey key, long ownerEpoch, String stateDigest) {
        Objects.requireNonNull(key, "key");
        Descriptors.Descriptor request = WarZoneProto.reportFlushedRequest();
        DynamicMessage response = channel.call(WarZoneMethods.REPORT_FLUSHED,
                DynamicMessage.newBuilder(request)
                        .setField(WarZoneProto.field(request, "purpose"), key.purpose())
                        .setField(WarZoneProto.field(request, "snapshot_version"), key.snapshotVersion())
                        .setField(WarZoneProto.field(request, "group_index"), key.groupIndex())
                        .setField(WarZoneProto.field(request, "owner_epoch"), ownerEpoch)
                        .setField(WarZoneProto.field(request, "node_id"), "")
                        .setField(WarZoneProto.field(request, "state_digest"),
                                stateDigest == null ? "" : stateDigest)
                        .build());
        Descriptors.Descriptor descriptor = response.getDescriptorForType();
        boolean accepted = (Boolean) response.getField(WarZoneProto.field(descriptor, "accepted"));
        return accepted
                ? Optional.of((Long) response.getField(WarZoneProto.field(descriptor, "owner_epoch")))
                : Optional.empty();
    }

    /** 发布承载方案。 */
    public PlacementPublishResult publishPlacement(PlacementPlan plan, long expectedRevision, String operator,
                                                  boolean force) {
        Objects.requireNonNull(plan, "plan");
        Descriptors.Descriptor request = WarZoneProto.publishPlacementRequest();
        Descriptors.Descriptor placementDescriptor = WarZoneProto.placementSnapshot();
        DynamicMessage.Builder placement = DynamicMessage.newBuilder(placementDescriptor)
                .setField(WarZoneProto.field(placementDescriptor, "purpose"), plan.purpose())
                .setField(WarZoneProto.field(placementDescriptor, "snapshot_version"), plan.snapshotVersion())
                .setField(WarZoneProto.field(placementDescriptor, "placement_version"), 0L)
                .setField(WarZoneProto.field(placementDescriptor, "policy_version"), plan.policyVersion())
                .setField(WarZoneProto.field(placementDescriptor, "digest"), plan.digest());
        for (var group : plan.placements()) {
            placement.addRepeatedField(WarZoneProto.field(placementDescriptor, "group"),
                    PlacementCodec.toGroupMessage(group));
        }
        DynamicMessage.Builder builder = DynamicMessage.newBuilder(request)
                .setField(WarZoneProto.field(request, "purpose"), plan.purpose())
                .setField(WarZoneProto.field(request, "placement"), placement.build())
                .setField(WarZoneProto.field(request, "expected_revision"), expectedRevision)
                .setField(WarZoneProto.field(request, "operator"), operator)
                .setField(WarZoneProto.field(request, "force"), force);

        DynamicMessage response = channel.call(WarZoneMethods.PUBLISH_PLACEMENT, builder.build());
        Descriptors.Descriptor descriptor = response.getDescriptorForType();
        return new PlacementPublishResult(
                (Boolean) response.getField(WarZoneProto.field(descriptor, "published")),
                (Long) response.getField(WarZoneProto.field(descriptor, "revision")),
                (Long) response.getField(WarZoneProto.field(descriptor, "placement_version")),
                (String) response.getField(WarZoneProto.field(descriptor, "reason")));
    }

    /** 手工切主 / 应急强切。 */
    public SwitchoverResult switchover(ShardKey key, long expectedEpoch, String targetNodeId, String operator,
                                       String reason, boolean force) {
        Objects.requireNonNull(key, "key");
        Descriptors.Descriptor request = WarZoneProto.switchoverRequest();
        DynamicMessage response = channel.call(WarZoneMethods.SWITCHOVER_SHARD,
                DynamicMessage.newBuilder(request)
                        .setField(WarZoneProto.field(request, "purpose"), key.purpose())
                        .setField(WarZoneProto.field(request, "snapshot_version"), key.snapshotVersion())
                        .setField(WarZoneProto.field(request, "group_index"), key.groupIndex())
                        .setField(WarZoneProto.field(request, "target_node_id"), targetNodeId)
                        .setField(WarZoneProto.field(request, "expected_epoch"), expectedEpoch)
                        .setField(WarZoneProto.field(request, "operator"), operator)
                        .setField(WarZoneProto.field(request, "reason"), reason)
                        .setField(WarZoneProto.field(request, "force"), force)
                        .build());
        Descriptors.Descriptor descriptor = response.getDescriptorForType();
        return new SwitchoverResult(
                (Boolean) response.getField(WarZoneProto.field(descriptor, "accepted")),
                (Long) response.getField(WarZoneProto.field(descriptor, "owner_epoch")),
                (String) response.getField(WarZoneProto.field(descriptor, "owner_node_id")),
                (String) response.getField(WarZoneProto.field(descriptor, "state")),
                (String) response.getField(WarZoneProto.field(descriptor, "message")));
    }

    /**
     * 交接对账不通过：把这一组退回给交接前的持有者（代次再 +1）。
     *
     * @param expectedEpoch 本节点（新主）当前持有的代次
     * @param nodeId        发起方节点 id（进控制面日志）
     * @param reason        对账失败原因（进控制面日志与告警）
     */
    public RevertResult revertHandoff(ShardKey key, long expectedEpoch, String nodeId, String reason) {
        Objects.requireNonNull(key, "key");
        Descriptors.Descriptor request = WarZoneProto.revertHandoffRequest();
        DynamicMessage response = channel.call(WarZoneMethods.REVERT_SHARD_HANDOFF,
                DynamicMessage.newBuilder(request)
                        .setField(WarZoneProto.field(request, "purpose"), key.purpose())
                        .setField(WarZoneProto.field(request, "snapshot_version"), key.snapshotVersion())
                        .setField(WarZoneProto.field(request, "group_index"), key.groupIndex())
                        .setField(WarZoneProto.field(request, "expected_epoch"), expectedEpoch)
                        .setField(WarZoneProto.field(request, "node_id"), nodeId == null ? "" : nodeId)
                        .setField(WarZoneProto.field(request, "reason"), reason == null ? "" : reason)
                        .build());
        Descriptors.Descriptor descriptor = response.getDescriptorForType();
        return new RevertResult(
                (Boolean) response.getField(WarZoneProto.field(descriptor, "accepted")),
                (Long) response.getField(WarZoneProto.field(descriptor, "owner_epoch")),
                (String) response.getField(WarZoneProto.field(descriptor, "owner_node_id")),
                (String) response.getField(WarZoneProto.field(descriptor, "message")));
    }

    /**
     * 回退结论。
     *
     * @param accepted    是否接受（拒绝通常是代次不匹配或没有可回退的原主）
     * @param ownerEpoch  回退后的代次
     * @param ownerNodeId 回退后的持有者
     * @param message     说明
     */
    public record RevertResult(boolean accepted, long ownerEpoch, String ownerNodeId, String message) {
    }

    /**
     * 切主结论。
     *
     * @param accepted 是否接受（接受 = 已进入 MIGRATING 或已强切）
     */
    public record SwitchoverResult(boolean accepted, long ownerEpoch, String ownerNodeId, String state,
                                   String message) {
    }

    @Override
    public void close() {
        channel.close();
    }
}
