package com.zyd.game.rpc.warzone;

import com.google.protobuf.Descriptors;
import com.google.protobuf.DynamicMessage;
import com.zyd.game.misc.warzone.WarZoneNotPublishedException;
import com.zyd.game.misc.warzone.WarZoneQuery;
import com.zyd.game.misc.warzone.WarZoneRef;
import com.zyd.game.misc.warzone.WarZoneSnapshot;

import io.grpc.ServerServiceDefinition;
import io.grpc.Status;
import io.grpc.stub.ServerCalls;
import io.grpc.stub.StreamObserver;

/**
 * 读面的服务端：把 {@link WarZoneQuery} 暴露成 gRPC 方法。
 *
 * <p><b>本类不含领域逻辑</b>：取哪个版本、哪个服属于哪个战区，全在 misc。这里只做两件容易做错的事：
 * <ol>
 *   <li><b>把领域结论映射成状态</b>：「这个时刻没有可用版本」是 {@code NOT_PUBLISHED} <b>状态</b>，
 *       不是 gRPC 错误 —— 前者是调用方要判断/显示的正常结论，后者会被当成「服务坏了」并触发重试；</li>
 *   <li><b>不吞异常</b>：未预期的运行期异常一律 {@code INTERNAL} 并带类名与消息，
 *       否则客户端只看到 {@code UNKNOWN}（RPC02 踩过：gRPC 把服务端异常折成 UNKNOWN，
 *       第一反应会去查序列化）。</li>
 * </ol>
 *
 * <p><b>并发</b>：gRPC 的 netty 线程池会并发进入这些 handler；{@link WarZoneQuery} 契约要求实现线程安全。
 */
public final class WarZoneQueryService {

    private final WarZoneQuery query;

    public WarZoneQueryService(WarZoneQuery query) {
        this.query = query;
    }

    /** 绑定成服务定义（由 {@code RpcServer} 挂到端口上）。 */
    public ServerServiceDefinition bind() {
        return ServerServiceDefinition.builder(WarZoneMethods.QUERY_SERVICE_NAME)
                .addMethod(WarZoneMethods.GET_SNAPSHOT, ServerCalls.asyncUnaryCall(this::getSnapshot))
                .addMethod(WarZoneMethods.LIST_SNAPSHOTS, ServerCalls.asyncUnaryCall(this::listSnapshots))
                .addMethod(WarZoneMethods.GET_REVISION, ServerCalls.asyncUnaryCall(this::getRevision))
                .addMethod(WarZoneMethods.ROUTE, ServerCalls.asyncUnaryCall(this::route))
                .build();
    }

    private void getSnapshot(DynamicMessage request, StreamObserver<DynamicMessage> observer) {
        try {
            Descriptors.Descriptor descriptor = request.getDescriptorForType();
            String purpose = (String) request.getField(WarZoneProto.field(descriptor, "purpose"));
            if (purpose.isBlank()) {
                observer.onError(Status.INVALID_ARGUMENT.withDescription("purpose 不能为空").asRuntimeException());
                return;
            }
            Descriptors.FieldDescriptor atField = null;
            for (Descriptors.OneofDescriptor oneof : descriptor.getOneofs()) {
                if ("at".equals(oneof.getName())) {
                    atField = request.getOneofFieldDescriptor(oneof);
                }
            }
            if (atField == null) {
                observer.onError(Status.INVALID_ARGUMENT
                        .withDescription("必须给 at_ms / snapshot_version / latest 之一").asRuntimeException());
                return;
            }

            if ("latest".equals(atField.getName())) {
                // 「最新」可能还没生效（未来发布）—— 节点预加载下一期靠它，不能按时刻查替代。
                java.util.Optional<WarZoneSnapshot> found = query.latestFor(purpose);
                if (found.isEmpty()) {
                    observer.onNext(snapshotResponse("NOT_PUBLISHED", null,
                            "用途 " + purpose + " 从未发布过任何版本"));
                } else {
                    observer.onNext(snapshotResponse("OK", found.get(), "ok"));
                }
                observer.onCompleted();
                return;
            }

            if ("snapshot_version".equals(atField.getName())) {
                long version = (Long) request.getField(atField);
                java.util.Optional<WarZoneSnapshot> found = query.versionFor(purpose, version);
                if (found.isEmpty()) {
                    observer.onNext(snapshotResponse("VERSION_NOT_FOUND", null,
                            "用途 " + purpose + " 没有版本 " + version + "（不要退化成「用最新版本」）"));
                } else {
                    observer.onNext(snapshotResponse("OK", found.get(), "ok"));
                }
                observer.onCompleted();
                return;
            }

            long atMs = (Long) request.getField(atField);
            try {
                observer.onNext(snapshotResponse("OK", query.snapshotFor(purpose, atMs), "ok"));
            } catch (WarZoneNotPublishedException e) {
                observer.onNext(snapshotResponse("NOT_PUBLISHED", null, e.getMessage()));
            }
            observer.onCompleted();
        } catch (RuntimeException e) {
            observer.onError(internal("GetWarZoneSnapshot", e));
        }
    }

    /**
     * 「区间内发布过哪些版本」。空列表是<b>正常结论</b>（该区间没发布），不是错误 ——
     * 所以不带 status 字段，用空 {@code snapshot} 表示。
     */
    private void listSnapshots(DynamicMessage request, StreamObserver<DynamicMessage> observer) {
        try {
            Descriptors.Descriptor descriptor = request.getDescriptorForType();
            String purpose = (String) request.getField(WarZoneProto.field(descriptor, "purpose"));
            long fromMs = (Long) request.getField(WarZoneProto.field(descriptor, "from_ms"));
            long toMs = (Long) request.getField(WarZoneProto.field(descriptor, "to_ms"));
            if (purpose.isBlank()) {
                observer.onError(Status.INVALID_ARGUMENT.withDescription("purpose 不能为空").asRuntimeException());
                return;
            }
            if (toMs <= fromMs) {
                observer.onError(Status.INVALID_ARGUMENT
                        .withDescription("区间必须非空：from_ms=" + fromMs + "，to_ms=" + toMs)
                        .asRuntimeException());
                return;
            }
            Descriptors.Descriptor response = WarZoneProto.listSnapshotsResponse();
            Descriptors.FieldDescriptor snapshotField = WarZoneProto.field(response, "snapshot");
            DynamicMessage.Builder builder = DynamicMessage.newBuilder(response)
                    .setField(WarZoneProto.field(response, "message"), "ok");
            java.util.List<WarZoneSnapshot> found = query.history(purpose, fromMs, toMs);
            for (WarZoneSnapshot snapshot : found) {
                builder.addRepeatedField(snapshotField, WarZoneSnapshotCodec.toSnapshotMessage(snapshot));
            }
            observer.onNext(builder.build());
            observer.onCompleted();
        } catch (RuntimeException e) {
            observer.onError(internal("ListWarZoneSnapshots", e));
        }
    }

    /** 当前修订号（乐观锁令牌）。返回 0 表示从未发布过，这是正常值不是错误。 */
    private void getRevision(DynamicMessage request, StreamObserver<DynamicMessage> observer) {
        try {
            Descriptors.Descriptor descriptor = request.getDescriptorForType();
            String purpose = (String) request.getField(WarZoneProto.field(descriptor, "purpose"));
            if (purpose.isBlank()) {
                observer.onError(Status.INVALID_ARGUMENT.withDescription("purpose 不能为空").asRuntimeException());
                return;
            }
            Descriptors.Descriptor response = WarZoneProto.revisionResponse();
            observer.onNext(DynamicMessage.newBuilder(response)
                    .setField(WarZoneProto.field(response, "revision"), query.currentRevision(purpose))
                    .build());
            observer.onCompleted();
        } catch (RuntimeException e) {
            observer.onError(internal("GetWarZoneRevision", e));
        }
    }

    private void route(DynamicMessage request, StreamObserver<DynamicMessage> observer) {
        try {
            Descriptors.Descriptor descriptor = request.getDescriptorForType();
            String purpose = (String) request.getField(WarZoneProto.field(descriptor, "purpose"));
            long atMs = (Long) request.getField(WarZoneProto.field(descriptor, "at_ms"));
            int zoneId = (Integer) request.getField(WarZoneProto.field(descriptor, "zone_id"));
            if (purpose.isBlank()) {
                observer.onError(Status.INVALID_ARGUMENT.withDescription("purpose 不能为空").asRuntimeException());
                return;
            }
            Descriptors.Descriptor response = WarZoneProto.routeResponse();
            try {
                WarZoneSnapshot snapshot = query.snapshotFor(purpose, atMs);
                WarZoneRef ref = snapshot.warZoneOf(zoneId);
                DynamicMessage.Builder builder = DynamicMessage.newBuilder(response)
                        .setField(WarZoneProto.field(response, "snapshot_version"), snapshot.snapshotVersion())
                        .setField(WarZoneProto.field(response, "message"),
                                ref == null ? "该服在本版本被排除（合法结果）" : "ok");
                if (ref == null) {
                    builder.setField(WarZoneProto.field(response, "status"),
                            WarZoneProto.status(response, "EXCLUDED"));
                } else {
                    builder.setField(WarZoneProto.field(response, "status"),
                            WarZoneProto.status(response, "OK"));
                    builder.setField(WarZoneProto.field(response, "war_zone"),
                            WarZoneSnapshotCodec.toWarZoneMessage(snapshot.warZone(ref)));
                }
                observer.onNext(builder.build());
            } catch (WarZoneNotPublishedException e) {
                observer.onNext(DynamicMessage.newBuilder(response)
                        .setField(WarZoneProto.field(response, "status"),
                                WarZoneProto.status(response, "NOT_PUBLISHED"))
                        .setField(WarZoneProto.field(response, "message"), e.getMessage())
                        .build());
            }
            observer.onCompleted();
        } catch (RuntimeException e) {
            observer.onError(internal("WarZoneRoute", e));
        }
    }

    private static DynamicMessage snapshotResponse(String status, WarZoneSnapshot snapshot, String message) {
        Descriptors.Descriptor response = WarZoneProto.getSnapshotResponse();
        DynamicMessage.Builder builder = DynamicMessage.newBuilder(response)
                .setField(WarZoneProto.field(response, "status"), WarZoneProto.status(response, status))
                .setField(WarZoneProto.field(response, "message"), message);
        if (snapshot != null) {
            builder.setField(WarZoneProto.field(response, "snapshot"),
                    WarZoneSnapshotCodec.toSnapshotMessage(snapshot));
        }
        return builder.build();
    }

    private static RuntimeException internal(String method, RuntimeException cause) {
        return Status.INTERNAL
                .withDescription(method + " 失败：" + cause.getClass().getSimpleName() + " - " + cause.getMessage())
                .withCause(cause)
                .asRuntimeException();
    }
}