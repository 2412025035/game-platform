package com.zyd.game.rpc.warzone;

import java.util.Optional;

import com.google.protobuf.Descriptors;
import com.google.protobuf.DynamicMessage;
import com.zyd.game.misc.warzone.WarZoneQuery;
import com.zyd.game.misc.warzone.WarZoneSnapshot;
import com.zyd.game.misc.warzone.placement.NodeDirectory;
import com.zyd.game.misc.warzone.placement.PlacementQuery;
import com.zyd.game.misc.warzone.placement.PlacementSnapshot;
import com.zyd.game.misc.warzone.placement.ShardLease;

import io.grpc.ServerServiceDefinition;
import io.grpc.Status;
import io.grpc.stub.ServerCalls;
import io.grpc.stub.StreamObserver;

/**
 * 承载分片的<b>只读服务端</b>：节点目录、承载方案、某节点持有的租约。
 *
 * <p><b>为什么单独一个 service</b>：与领域接口同一条边界 —— 只引这条服务的进程拿不到改主能力。
 * 把读与写挂进同一个 service，等于「想知道路由」必须先拿到「能切主」的端口。
 *
 * <p><b>「没发布」是状态不是错误</b>：{@code NOT_FOUND} 是正常结论（还没排承载），
 * 做成 gRPC 错误会让客户端重试一个永远失败的请求。
 *
 * <p><b>并发</b>：gRPC 线程池并发进入；依赖的两个查询接口都要求实现线程安全。
 */
public final class PlacementQueryService {

    private final PlacementQuery query;

    private final WarZoneQuery warZoneQuery;

    public PlacementQueryService(PlacementQuery query, WarZoneQuery warZoneQuery) {
        this.query = query;
        this.warZoneQuery = warZoneQuery;
    }

    public ServerServiceDefinition bind() {
        return ServerServiceDefinition.builder(WarZoneMethods.PLACEMENT_QUERY_SERVICE_NAME)
                .addMethod(WarZoneMethods.GET_PLACEMENT, ServerCalls.asyncUnaryCall(this::getPlacement))
                .addMethod(WarZoneMethods.GET_NODE_DIRECTORY, ServerCalls.asyncUnaryCall(this::getNodeDirectory))
                .addMethod(WarZoneMethods.LIST_ACTIVE_SHARDS, ServerCalls.asyncUnaryCall(this::listActiveShards))
                .build();
    }

    private void getPlacement(DynamicMessage request, StreamObserver<DynamicMessage> observer) {
        try {
            Descriptors.Descriptor descriptor = request.getDescriptorForType();
            String purpose = (String) request.getField(WarZoneProto.field(descriptor, "purpose"));
            if (purpose.isBlank()) {
                observer.onError(Status.INVALID_ARGUMENT.withDescription("purpose 不能为空").asRuntimeException());
                return;
            }
            long snapshotVersion = (Long) request.getField(WarZoneProto.field(descriptor, "snapshot_version"));
            if (snapshotVersion <= 0) {
                Optional<WarZoneSnapshot> latest = warZoneQuery.latestFor(purpose);
                if (latest.isEmpty()) {
                    observePlacement(observer, Optional.empty(),
                            "用途 " + purpose + " 从未发布过战区版本，因此也没有承载方案");
                    return;
                }
                snapshotVersion = latest.get().snapshotVersion();
            }
            long placementVersion = (Long) request.getField(WarZoneProto.field(descriptor, "placement_version"));
            Optional<PlacementSnapshot> found = placementVersion <= 0
                    ? query.latest(purpose, snapshotVersion)
                    : query.byVersion(purpose, snapshotVersion, placementVersion);
            observePlacement(observer, found, found.isEmpty()
                    ? "用途 " + purpose + " 战区版本 v" + snapshotVersion + " 没有承载方案"
                    : "ok");
        } catch (RuntimeException e) {
            observer.onError(Status.INTERNAL
                    .withDescription("GetPlacementSnapshot 失败：" + e.getClass().getSimpleName()
                            + " - " + e.getMessage())
                    .withCause(e).asRuntimeException());
        }
    }

    private static void observePlacement(StreamObserver<DynamicMessage> observer,
                                         Optional<PlacementSnapshot> found, String message) {
        Descriptors.Descriptor response = WarZoneProto.getPlacementResponse();
        DynamicMessage.Builder builder = DynamicMessage.newBuilder(response)
                .setField(WarZoneProto.field(response, "status"),
                        WarZoneProto.status(response, found.isPresent() ? "OK" : "NOT_FOUND"))
                .setField(WarZoneProto.field(response, "message"), message);
        found.ifPresent(placement -> builder.setField(WarZoneProto.field(response, "placement"),
                PlacementCodec.toPlacementMessage(placement)));
        observer.onNext(builder.build());
        observer.onCompleted();
    }

    private void getNodeDirectory(DynamicMessage request, StreamObserver<DynamicMessage> observer) {
        try {
            Descriptors.Descriptor descriptor = request.getDescriptorForType();
            String pool = (String) request.getField(WarZoneProto.field(descriptor, "node_pool"));
            NodeDirectory directory = query.nodeDirectory();
            Descriptors.Descriptor response = WarZoneProto.nodeDirectoryResponse();
            DynamicMessage.Builder builder = DynamicMessage.newBuilder(response)
                    .setField(WarZoneProto.field(response, "message"), "ok");
            for (var node : directory.nodes()) {
                if (pool == null || pool.isBlank() || node.inPool(pool)) {
                    builder.addRepeatedField(WarZoneProto.field(response, "node"),
                            PlacementCodec.toNodeMessage(node));
                }
            }
            observer.onNext(builder.build());
            observer.onCompleted();
        } catch (RuntimeException e) {
            observer.onError(Status.INTERNAL.withDescription("GetNodeDirectory 失败：" + e.getMessage())
                    .withCause(e).asRuntimeException());
        }
    }

    private void listActiveShards(DynamicMessage request, StreamObserver<DynamicMessage> observer) {
        try {
            Descriptors.Descriptor descriptor = request.getDescriptorForType();
            String nodeId = (String) request.getField(WarZoneProto.field(descriptor, "node_id"));
            if (nodeId.isBlank()) {
                observer.onError(Status.INVALID_ARGUMENT.withDescription("node_id 不能为空").asRuntimeException());
                return;
            }
            Descriptors.Descriptor response = WarZoneProto.listActiveShardsResponse();
            DynamicMessage.Builder builder = DynamicMessage.newBuilder(response)
                    .setField(WarZoneProto.field(response, "message"), "ok");
            for (ShardLease lease : query.leasesOf(nodeId)) {
                builder.addRepeatedField(WarZoneProto.field(response, "lease"),
                        PlacementCodec.toLeaseMessage(lease));
            }
            observer.onNext(builder.build());
            observer.onCompleted();
        } catch (RuntimeException e) {
            observer.onError(Status.INTERNAL.withDescription("ListActiveShardsForNode 失败：" + e.getMessage())
                    .withCause(e).asRuntimeException());
        }
    }
}
