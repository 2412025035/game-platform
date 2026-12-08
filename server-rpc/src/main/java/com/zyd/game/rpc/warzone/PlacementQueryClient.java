package com.zyd.game.rpc.warzone;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import com.google.protobuf.Descriptors;
import com.google.protobuf.DynamicMessage;
import com.zyd.game.misc.warzone.placement.CrossNodeInfo;
import com.zyd.game.misc.warzone.placement.PlacementSnapshot;
import com.zyd.game.misc.warzone.placement.ShardLease;
import com.zyd.game.rpc.core.RpcChannel;

/**
 * 承载分片的<b>只读客户端</b>（游戏服路由、跨服宿主装载、GM 页面用）。
 *
 * <p><b>「没发布」用空值表达</b>：服务端把 {@code NOT_FOUND} 作为正常状态返回，
 * 这里折成 {@link Optional#empty()}；传输故障（没拿到应答）<b>照常抛</b> ——
 * 两者的处置完全不同（等发布 vs 查链路）。
 *
 * <p><b>并发</b>：{@link RpcChannel} 线程安全；本类无状态。创建方负责 {@link #close()}。
 */
public final class PlacementQueryClient implements AutoCloseable {

    private final RpcChannel channel;

    private PlacementQueryClient(RpcChannel channel) {
        this.channel = channel;
    }

    public static PlacementQueryClient connect(String host, int port, long deadlineMs) {
        return new PlacementQueryClient(RpcChannel.connect(host, port, deadlineMs));
    }

    /**
     * 取承载方案。
     *
     * @param snapshotVersion  战区快照版本；{@code 0} = 该用途最新已发布版本（由服务端解析）
     * @param placementVersion {@code 0} = 该战区版本下最新
     */
    public Optional<PlacementSnapshot> placement(String purpose, long snapshotVersion, long placementVersion) {
        Objects.requireNonNull(purpose, "purpose");
        Descriptors.Descriptor request = WarZoneProto.getPlacementRequest();
        DynamicMessage response = channel.call(WarZoneMethods.GET_PLACEMENT,
                DynamicMessage.newBuilder(request)
                        .setField(WarZoneProto.field(request, "purpose"), purpose)
                        .setField(WarZoneProto.field(request, "snapshot_version"), snapshotVersion)
                        .setField(WarZoneProto.field(request, "placement_version"), placementVersion)
                        .build());
        if (!"OK".equals(PlacementCodec.statusName(response))) {
            return Optional.empty();
        }
        Descriptors.Descriptor responseDescriptor = response.getDescriptorForType();
        DynamicMessage placement = (DynamicMessage) response.getField(
                WarZoneProto.field(responseDescriptor, "placement"));
        return Optional.of(PlacementCodec.toPlacement(placement));
    }

    /** 节点目录；{@code pool} 为空 = 全部。 */
    public List<CrossNodeInfo> nodeDirectory(String pool) {
        Descriptors.Descriptor request = WarZoneProto.nodeDirectoryRequest();
        DynamicMessage response = channel.call(WarZoneMethods.GET_NODE_DIRECTORY,
                DynamicMessage.newBuilder(request)
                        .setField(WarZoneProto.field(request, "node_pool"), pool == null ? "" : pool)
                        .build());
        Descriptors.Descriptor descriptor = response.getDescriptorForType();
        List<CrossNodeInfo> nodes = new ArrayList<>();
        for (Object raw : (List<?>) response.getField(WarZoneProto.field(descriptor, "node"))) {
            nodes.add(PlacementCodec.toNode((DynamicMessage) raw));
        }
        return List.copyOf(nodes);
    }

    /** 某节点持有的租约（ACTIVE 与 MIGRATING）。 */
    public List<ShardLease> activeShards(String nodeId) {
        Objects.requireNonNull(nodeId, "nodeId");
        Descriptors.Descriptor request = WarZoneProto.listActiveShardsRequest();
        DynamicMessage response = channel.call(WarZoneMethods.LIST_ACTIVE_SHARDS,
                DynamicMessage.newBuilder(request)
                        .setField(WarZoneProto.field(request, "node_id"), nodeId)
                        .build());
        Descriptors.Descriptor descriptor = response.getDescriptorForType();
        List<ShardLease> leases = new ArrayList<>();
        for (Object raw : (List<?>) response.getField(WarZoneProto.field(descriptor, "lease"))) {
            leases.add(PlacementCodec.toLease((DynamicMessage) raw));
        }
        return List.copyOf(leases);
    }

    @Override
    public void close() {
        channel.close();
    }
}
