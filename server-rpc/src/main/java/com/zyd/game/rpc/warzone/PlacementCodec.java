package com.zyd.game.rpc.warzone;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import com.google.protobuf.Descriptors;
import com.google.protobuf.DynamicMessage;
import com.zyd.game.misc.warzone.placement.CrossNodeInfo;
import com.zyd.game.misc.warzone.placement.CrossNodeRole;
import com.zyd.game.misc.warzone.placement.CrossNodeStatus;
import com.zyd.game.misc.warzone.placement.GroupPlacement;
import com.zyd.game.misc.warzone.placement.LeaseState;
import com.zyd.game.misc.warzone.placement.PlacementSnapshot;
import com.zyd.game.misc.warzone.placement.ShardKey;
import com.zyd.game.misc.warzone.placement.ShardLease;

/**
 * 承载分片消息 ↔ 领域对象的<b>唯一编解码</b>。
 *
 * <p><b>摘要原样搬运</b>：与 {@code WarZoneSnapshotCodec} 同一条理由 —— 接收方重算等于
 * 引入第二份规范文本实现，排序规则一旦不同，同一份内容会得到两个摘要。
 *
 * <p><b>并发</b>：全部静态方法，无状态。
 */
public final class PlacementCodec {

    private PlacementCodec() {
    }

    // ------------------------------------------------------------------ 节点

    public static DynamicMessage toNodeMessage(CrossNodeInfo node) {
        Descriptors.Descriptor descriptor = WarZoneProto.crossNode();
        DynamicMessage.Builder builder = DynamicMessage.newBuilder(descriptor)
                .setField(WarZoneProto.field(descriptor, "node_id"), node.nodeId())
                .setField(WarZoneProto.field(descriptor, "role"), node.role().name())
                .setField(WarZoneProto.field(descriptor, "status"), node.status().name())
                .setField(WarZoneProto.field(descriptor, "weight"), node.weight())
                .setField(WarZoneProto.field(descriptor, "host"), node.host())
                .setField(WarZoneProto.field(descriptor, "port"), node.port())
                .setField(WarZoneProto.field(descriptor, "generation"), node.generation());
        for (String pool : node.nodePools()) {
            builder.addRepeatedField(WarZoneProto.field(descriptor, "node_pool"), pool);
        }
        for (String purpose : node.enabledPurposes()) {
            builder.addRepeatedField(WarZoneProto.field(descriptor, "enabled_purpose"), purpose);
        }
        return builder.build();
    }

    public static CrossNodeInfo toNode(DynamicMessage message) {
        Descriptors.Descriptor descriptor = message.getDescriptorForType();
        return new CrossNodeInfo(
                (String) message.getField(WarZoneProto.field(descriptor, "node_id")),
                CrossNodeRole.valueOf(((String) message.getField(WarZoneProto.field(descriptor, "role"))).trim()),
                CrossNodeStatus.valueOf(((String) message.getField(WarZoneProto.field(descriptor, "status"))).trim()),
                strings(message, descriptor, "node_pool"),
                strings(message, descriptor, "enabled_purpose"),
                (Integer) message.getField(WarZoneProto.field(descriptor, "weight")),
                (String) message.getField(WarZoneProto.field(descriptor, "host")),
                (Integer) message.getField(WarZoneProto.field(descriptor, "port")),
                (Long) message.getField(WarZoneProto.field(descriptor, "generation")));
    }

    // ------------------------------------------------------------------ 承载方案

    public static DynamicMessage toGroupMessage(GroupPlacement placement) {
        Descriptors.Descriptor descriptor = WarZoneProto.groupPlacement();
        return DynamicMessage.newBuilder(descriptor)
                .setField(WarZoneProto.field(descriptor, "group_index"), placement.groupIndex())
                .setField(WarZoneProto.field(descriptor, "owner_node_id"), placement.ownerNodeId())
                .setField(WarZoneProto.field(descriptor, "owner_epoch"), placement.ownerEpoch())
                .build();
    }

    public static GroupPlacement toGroup(DynamicMessage message) {
        Descriptors.Descriptor descriptor = message.getDescriptorForType();
        return new GroupPlacement(
                (Integer) message.getField(WarZoneProto.field(descriptor, "group_index")),
                (String) message.getField(WarZoneProto.field(descriptor, "owner_node_id")),
                (Long) message.getField(WarZoneProto.field(descriptor, "owner_epoch")));
    }

    public static DynamicMessage toPlacementMessage(PlacementSnapshot snapshot) {
        Descriptors.Descriptor descriptor = WarZoneProto.placementSnapshot();
        DynamicMessage.Builder builder = DynamicMessage.newBuilder(descriptor)
                .setField(WarZoneProto.field(descriptor, "purpose"), snapshot.purpose())
                .setField(WarZoneProto.field(descriptor, "snapshot_version"), snapshot.snapshotVersion())
                .setField(WarZoneProto.field(descriptor, "placement_version"), snapshot.placementVersion())
                .setField(WarZoneProto.field(descriptor, "policy_version"), snapshot.policyVersion())
                .setField(WarZoneProto.field(descriptor, "digest"), snapshot.digest());
        for (GroupPlacement placement : snapshot.placements()) {
            builder.addRepeatedField(WarZoneProto.field(descriptor, "group"), toGroupMessage(placement));
        }
        return builder.build();
    }

    /** 只读归属（不接受版本与摘要：发布时它们由服务端算/分配）。 */
    public static List<GroupPlacement> toPlacements(DynamicMessage placementMessage) {
        Descriptors.Descriptor descriptor = placementMessage.getDescriptorForType();
        List<GroupPlacement> placements = new ArrayList<>();
        for (Object raw : (List<?>) placementMessage.getField(WarZoneProto.field(descriptor, "group"))) {
            placements.add(toGroup((DynamicMessage) raw));
        }
        return placements;
    }

    // ------------------------------------------------------------------ 租约

    public static DynamicMessage toLeaseMessage(ShardLease lease) {
        Descriptors.Descriptor descriptor = WarZoneProto.shardLease();
        return DynamicMessage.newBuilder(descriptor)
                .setField(WarZoneProto.field(descriptor, "purpose"), lease.purpose())
                .setField(WarZoneProto.field(descriptor, "snapshot_version"), lease.snapshotVersion())
                .setField(WarZoneProto.field(descriptor, "group_index"), lease.groupIndex())
                .setField(WarZoneProto.field(descriptor, "owner_node_id"), lease.ownerNodeId())
                .setField(WarZoneProto.field(descriptor, "owner_epoch"), lease.ownerEpoch())
                .setField(WarZoneProto.field(descriptor, "state"), lease.state().name())
                .setField(WarZoneProto.field(descriptor, "target_node_id"), lease.targetNodeId())
                .setField(WarZoneProto.field(descriptor, "lease_expire_at_ms"), lease.leaseExpireAtMs())
                .setField(WarZoneProto.field(descriptor, "state_digest"), lease.stateDigest())
                .build();
    }

    public static ShardLease toLease(DynamicMessage message) {
        Descriptors.Descriptor descriptor = message.getDescriptorForType();
        return new ShardLease(
                (String) message.getField(WarZoneProto.field(descriptor, "purpose")),
                (Long) message.getField(WarZoneProto.field(descriptor, "snapshot_version")),
                (Integer) message.getField(WarZoneProto.field(descriptor, "group_index")),
                (String) message.getField(WarZoneProto.field(descriptor, "owner_node_id")),
                (Long) message.getField(WarZoneProto.field(descriptor, "owner_epoch")),
                LeaseState.valueOf(((String) message.getField(WarZoneProto.field(descriptor, "state"))).trim()),
                (String) message.getField(WarZoneProto.field(descriptor, "target_node_id")),
                (Long) message.getField(WarZoneProto.field(descriptor, "lease_expire_at_ms")),
                (String) message.getField(WarZoneProto.field(descriptor, "state_digest")));
    }

    // ------------------------------------------------------------------ 定位三元组

    public static DynamicMessage toShardKeyMessage(ShardKey key) {
        Descriptors.Descriptor descriptor = WarZoneProto.shardKey();
        return DynamicMessage.newBuilder(descriptor)
                .setField(WarZoneProto.field(descriptor, "purpose"), key.purpose())
                .setField(WarZoneProto.field(descriptor, "snapshot_version"), key.snapshotVersion())
                .setField(WarZoneProto.field(descriptor, "group_index"), key.groupIndex())
                .build();
    }

    public static ShardKey toShardKey(DynamicMessage message) {
        Descriptors.Descriptor descriptor = message.getDescriptorForType();
        return new ShardKey(
                (String) message.getField(WarZoneProto.field(descriptor, "purpose")),
                (Long) message.getField(WarZoneProto.field(descriptor, "snapshot_version")),
                (Integer) message.getField(WarZoneProto.field(descriptor, "group_index")));
    }

    /** 承载方案消息 → 领域快照（客户端用；摘要原样搬运）。 */
    public static PlacementSnapshot toPlacement(DynamicMessage message) {
        Descriptors.Descriptor descriptor = message.getDescriptorForType();
        return new PlacementSnapshot(
                (String) message.getField(WarZoneProto.field(descriptor, "purpose")),
                (Long) message.getField(WarZoneProto.field(descriptor, "snapshot_version")),
                (Long) message.getField(WarZoneProto.field(descriptor, "placement_version")),
                (Long) message.getField(WarZoneProto.field(descriptor, "policy_version")),
                toPlacements(message),
                (String) message.getField(WarZoneProto.field(descriptor, "digest")));
    }

    /** 状态字段的名字（例如 {@code OK} / {@code NOT_FOUND}）。 */
    public static String statusName(DynamicMessage message) {
        Descriptors.Descriptor descriptor = message.getDescriptorForType();
        Object value = message.getField(WarZoneProto.field(descriptor, "status"));
        return ((Descriptors.EnumValueDescriptor) value).getName();
    }

    private static Set<String> strings(DynamicMessage message, Descriptors.Descriptor descriptor, String name) {
        Set<String> values = new LinkedHashSet<>();
        for (Object raw : (List<?>) message.getField(WarZoneProto.field(descriptor, name))) {
            values.add((String) raw);
        }
        return Set.copyOf(values);
    }
}
