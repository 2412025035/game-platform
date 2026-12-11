package com.zyd.game.rpc.warzone;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.LongSupplier;

import com.google.protobuf.Descriptors;
import com.google.protobuf.DynamicMessage;
import com.zyd.game.misc.warzone.placement.GroupPlacement;
import com.zyd.game.misc.warzone.placement.LeaseGrant;
import com.zyd.game.misc.warzone.placement.PlacementPlan;
import com.zyd.game.misc.warzone.placement.PlacementPublishResult;
import com.zyd.game.misc.warzone.placement.PlacementQuery;
import com.zyd.game.misc.warzone.placement.PlacementSnapshot;
import com.zyd.game.misc.warzone.placement.ShardKey;
import com.zyd.game.misc.warzone.placement.ShardLease;
import com.zyd.game.rpc.warzone.publish.LeaseManager;
import com.zyd.game.rpc.warzone.publish.PlacementPublisher;
import com.zyd.game.rpc.warzone.store.CrossNodeStore;

import io.grpc.ServerServiceDefinition;
import io.grpc.Status;
import io.grpc.stub.ServerCalls;
import io.grpc.stub.StreamObserver;

/**
 * 承载分片的<b>控制服务端</b>：发布方案、节点注册/心跳、续租、刷库上报、手工切主。
 *
 * <p><b>为什么这些方法必须由控制面提供、而且只由控制面提供</b>：它们改的是「谁可以写某个逻辑战区」。
 * 一旦任何游戏服能调 {@code SwitchoverShard}，脑裂就从「运维失误」变成「一行代码」。
 *
 * <p><b>参数非法一律 INVALID_ARGUMENT、失败原因原样回</b>：与发布服务同一口径 ——
 * 让运维能从错误消息直接改配置，而不是从 UNKNOWN 去猜。
 *
 * <p><b>并发</b>：gRPC 线程池并发进入；依赖对象都要求线程安全，
 * 租约改主本身带代次乐观锁，重复调用返回「未接受」而不是覆盖别人的结果。
 */
public final class PlacementControlService {

    private final PlacementQuery query;

    private final PlacementPublisher publisher;

    private final LeaseManager leases;

    private final CrossNodeStore nodes;

    private final LongSupplier clockMs;

    public PlacementControlService(PlacementQuery query, PlacementPublisher publisher, LeaseManager leases,
                                   CrossNodeStore nodes, LongSupplier clockMs) {
        this.query = query;
        this.publisher = publisher;
        this.leases = leases;
        this.nodes = nodes;
        this.clockMs = clockMs;
    }

    public ServerServiceDefinition bind() {
        return ServerServiceDefinition.builder(WarZoneMethods.PLACEMENT_CONTROL_SERVICE_NAME)
                .addMethod(WarZoneMethods.PUBLISH_PLACEMENT, ServerCalls.asyncUnaryCall(this::publishPlacement))
                .addMethod(WarZoneMethods.REGISTER_NODE, ServerCalls.asyncUnaryCall(this::registerNode))
                .addMethod(WarZoneMethods.RENEW_LEASES, ServerCalls.asyncUnaryCall(this::renewLeases))
                .addMethod(WarZoneMethods.REPORT_FLUSHED, ServerCalls.asyncUnaryCall(this::reportFlushed))
                .addMethod(WarZoneMethods.SWITCHOVER_SHARD, ServerCalls.asyncUnaryCall(this::switchover))
                .addMethod(WarZoneMethods.REVERT_SHARD_HANDOFF, ServerCalls.asyncUnaryCall(this::revertHandoff))
                .build();
    }

    // ------------------------------------------------------------------ 发布方案

    private void publishPlacement(DynamicMessage request, StreamObserver<DynamicMessage> observer) {
        try {
            Descriptors.Descriptor descriptor = request.getDescriptorForType();
            String purpose = (String) request.getField(WarZoneProto.field(descriptor, "purpose"));
            String operator = (String) request.getField(WarZoneProto.field(descriptor, "operator"));
            if (purpose.isBlank()) {
                observer.onError(Status.INVALID_ARGUMENT.withDescription("purpose 不能为空").asRuntimeException());
                return;
            }
            if (operator.isBlank()) {
                observer.onError(Status.INVALID_ARGUMENT
                        .withDescription("operator 不能为空：发布记录要能回答「是谁改的」").asRuntimeException());
                return;
            }
            DynamicMessage placementMessage = (DynamicMessage) request.getField(
                    WarZoneProto.field(descriptor, "placement"));
            Descriptors.Descriptor placementDescriptor = placementMessage.getDescriptorForType();
            long snapshotVersion = (Long) placementMessage.getField(
                    WarZoneProto.field(placementDescriptor, "snapshot_version"));
            long policyVersion = (Long) placementMessage.getField(
                    WarZoneProto.field(placementDescriptor, "policy_version"));
            if (snapshotVersion <= 0 || policyVersion <= 0) {
                observer.onError(Status.INVALID_ARGUMENT
                        .withDescription("placement.snapshot_version 与 placement.policy_version 必须为正")
                        .asRuntimeException());
                return;
            }
            if (!purpose.equals(placementMessage.getField(WarZoneProto.field(placementDescriptor, "purpose")))) {
                observer.onError(Status.INVALID_ARGUMENT
                        .withDescription("purpose 与 placement.purpose 不一致").asRuntimeException());
                return;
            }
            List<GroupPlacement> placements = PlacementCodec.toPlacements(placementMessage);
            Optional<PlacementSnapshot> previous = query.latest(purpose, snapshotVersion);
            // 摘要由服务端按规范文本重算：客户端传来的摘要不可信，而「两份不同内容自称同一版本」
            // 只会在事后核对历史时暴露。
            PlacementPlan plan = PlacementPlan.rebuild(purpose, snapshotVersion, policyVersion, placements,
                    previous.orElse(null));
            PlacementPublishResult result = publisher.publish(plan,
                    (Long) request.getField(WarZoneProto.field(descriptor, "expected_revision")), operator,
                    (Boolean) request.getField(WarZoneProto.field(descriptor, "force")));

            Descriptors.Descriptor response = WarZoneProto.publishPlacementResponse();
            observer.onNext(DynamicMessage.newBuilder(response)
                    .setField(WarZoneProto.field(response, "published"), result.published())
                    .setField(WarZoneProto.field(response, "revision"), result.revision())
                    .setField(WarZoneProto.field(response, "placement_version"), result.placementVersion())
                    .setField(WarZoneProto.field(response, "reason"), result.reason())
                    .build());
            observer.onCompleted();
        } catch (IllegalArgumentException e) {
            observer.onError(Status.INVALID_ARGUMENT.withDescription(e.getMessage()).asRuntimeException());
        } catch (RuntimeException e) {
            observer.onError(Status.INTERNAL.withDescription("PublishPlacement 失败："
                    + e.getClass().getSimpleName() + " - " + e.getMessage()).withCause(e).asRuntimeException());
        }
    }

    // ------------------------------------------------------------------ 注册 / 续租

    private void registerNode(DynamicMessage request, StreamObserver<DynamicMessage> observer) {
        try {
            Descriptors.Descriptor descriptor = request.getDescriptorForType();
            DynamicMessage nodeMessage = (DynamicMessage) request.getField(WarZoneProto.field(descriptor, "node"));
            var node = nodes.registerOrHeartbeat(PlacementCodec.toNode(nodeMessage), clockMs.getAsLong());
            Descriptors.Descriptor response = WarZoneProto.registerNodeResponse();
            observer.onNext(DynamicMessage.newBuilder(response)
                    .setField(WarZoneProto.field(response, "node_id"), node.nodeId())
                    .setField(WarZoneProto.field(response, "generation"), node.generation())
                    .setField(WarZoneProto.field(response, "message"), "ok")
                    .build());
            observer.onCompleted();
        } catch (IllegalArgumentException e) {
            observer.onError(Status.INVALID_ARGUMENT.withDescription(e.getMessage()).asRuntimeException());
        } catch (RuntimeException e) {
            observer.onError(Status.INTERNAL.withDescription("RegisterOrHeartbeatNode 失败："
                    + e.getMessage()).withCause(e).asRuntimeException());
        }
    }

    private void renewLeases(DynamicMessage request, StreamObserver<DynamicMessage> observer) {
        try {
            Descriptors.Descriptor descriptor = request.getDescriptorForType();
            String nodeId = (String) request.getField(WarZoneProto.field(descriptor, "node_id"));
            if (nodeId.isBlank()) {
                observer.onError(Status.INVALID_ARGUMENT.withDescription("node_id 不能为空").asRuntimeException());
                return;
            }
            long generation = (Long) request.getField(WarZoneProto.field(descriptor, "generation"));
            List<ShardKey> shards = new ArrayList<>();
            for (Object raw : (List<?>) request.getField(WarZoneProto.field(descriptor, "shard"))) {
                DynamicMessage key = (DynamicMessage) raw;
                Descriptors.Descriptor keyDescriptor = key.getDescriptorForType();
                shards.add(new ShardKey(
                        (String) key.getField(WarZoneProto.field(keyDescriptor, "purpose")),
                        (Long) key.getField(WarZoneProto.field(keyDescriptor, "snapshot_version")),
                        (Integer) key.getField(WarZoneProto.field(keyDescriptor, "group_index"))));
            }
            List<LeaseGrant> grants = leases.acquireOrRenew(nodeId, generation, shards, clockMs.getAsLong());

            Descriptors.Descriptor response = WarZoneProto.renewLeasesResponse();
            DynamicMessage.Builder builder = DynamicMessage.newBuilder(response)
                    .setField(WarZoneProto.field(response, "message"), "ok");
            for (LeaseGrant grant : grants) {
                Descriptors.Descriptor grantDescriptor = WarZoneProto.leaseGrant();
                builder.addRepeatedField(WarZoneProto.field(response, "grant"),
                        DynamicMessage.newBuilder(grantDescriptor)
                                .setField(WarZoneProto.field(grantDescriptor, "lease"),
                                        PlacementCodec.toLeaseMessage(grant.lease()))
                                .setField(WarZoneProto.field(grantDescriptor, "granted"), grant.granted())
                                .setField(WarZoneProto.field(grantDescriptor, "directive"),
                                        grant.directive().name())
                                .setField(WarZoneProto.field(grantDescriptor, "reason"), grant.reason())
                                .build());
            }
            observer.onNext(builder.build());
            observer.onCompleted();
        } catch (IllegalArgumentException e) {
            observer.onError(Status.INVALID_ARGUMENT.withDescription(e.getMessage()).asRuntimeException());
        } catch (RuntimeException e) {
            observer.onError(Status.INTERNAL.withDescription("RenewShardLeases 失败：" + e.getMessage())
                    .withCause(e).asRuntimeException());
        }
    }

    // ------------------------------------------------------------------ 交接 / 切主

    private void reportFlushed(DynamicMessage request, StreamObserver<DynamicMessage> observer) {
        try {
            Descriptors.Descriptor descriptor = request.getDescriptorForType();
            ShardKey key = keyOf(request);
            long epoch = (Long) request.getField(WarZoneProto.field(descriptor, "owner_epoch"));
            // 对账摘要：原主刷库完成时算出的状态摘要，随交接记到租约上，供新主校验。
            String digest = (String) request.getField(WarZoneProto.field(descriptor, "state_digest"));
            Optional<ShardLease> switched = leases.completeHandoff(key, epoch, clockMs.getAsLong(), digest);
            // 设计 §4.2 第 3 步：切权与「发布新 placementVersion」必须一起发生 ——
            // 游戏服的路由表读的是方案（OwnerNodeId + OwnerEpoch），不是租约；
            // 只改租约会让刷新后的路由表仍然指向旧主，表现为「切主成功但流量永远回不来」。
            String republishNote = switched.isPresent()
                    ? republishFailure(key, switched.get(), "system:handoff")
                    : "";
            Descriptors.Descriptor response = WarZoneProto.reportFlushedResponse();
            observer.onNext(DynamicMessage.newBuilder(response)
                    .setField(WarZoneProto.field(response, "accepted"), switched.isPresent())
                    .setField(WarZoneProto.field(response, "owner_epoch"),
                            switched.map(ShardLease::ownerEpoch).orElse(epoch))
                    .setField(WarZoneProto.field(response, "owner_node_id"),
                            switched.map(ShardLease::ownerNodeId).orElse(""))
                    .setField(WarZoneProto.field(response, "message"), switched.isPresent() ? "ok" + republishNote
                            : "代次不匹配或该组不在 MIGRATING：原主可能已被判失联并切走，不要继续写")
                    .build());
            observer.onCompleted();
        } catch (IllegalArgumentException e) {
            observer.onError(Status.INVALID_ARGUMENT.withDescription(e.getMessage()).asRuntimeException());
        } catch (RuntimeException e) {
            observer.onError(Status.INTERNAL.withDescription("ReportShardFlushed 失败：" + e.getMessage())
                    .withCause(e).asRuntimeException());
        }
    }

    private void switchover(DynamicMessage request, StreamObserver<DynamicMessage> observer) {
        try {
            Descriptors.Descriptor descriptor = request.getDescriptorForType();
            ShardKey key = keyOf(request);
            String target = (String) request.getField(WarZoneProto.field(descriptor, "target_node_id"));
            String operator = (String) request.getField(WarZoneProto.field(descriptor, "operator"));
            long expectedEpoch = (Long) request.getField(WarZoneProto.field(descriptor, "expected_epoch"));
            boolean force = (Boolean) request.getField(WarZoneProto.field(descriptor, "force"));
            if (target.isBlank() || operator.isBlank()) {
                observer.onError(Status.INVALID_ARGUMENT
                        .withDescription("target_node_id 与 operator 都不能为空").asRuntimeException());
                return;
            }
            long now = clockMs.getAsLong();
            boolean accepted;
            Optional<ShardLease> switched;
            if (force) {
                switched = leases.forceSwitchover(key, expectedEpoch, target, now);
                accepted = switched.isPresent();
            } else {
                accepted = leases.beginSwitchover(key, expectedEpoch, target, now);
                switched = Optional.empty();
            }
            Descriptors.Descriptor response = WarZoneProto.switchoverResponse();
            DynamicMessage.Builder builder = DynamicMessage.newBuilder(response)
                    .setField(WarZoneProto.field(response, "accepted"), accepted)
                    .setField(WarZoneProto.field(response, "owner_epoch"),
                            switched.map(ShardLease::ownerEpoch).orElse(expectedEpoch))
                    .setField(WarZoneProto.field(response, "owner_node_id"),
                            switched.map(ShardLease::ownerNodeId).orElse(target))
                    .setField(WarZoneProto.field(response, "state"),
                            switched.map(lease -> lease.state().name()).orElse(accepted ? "MIGRATING" : "ACTIVE"))
                    .setField(WarZoneProto.field(response, "message"), accepted
                            ? (force ? "已强切（不等原主刷库）"
                                    + republishFailure(key, switched.orElseThrow(), operator)
                                    : "已进入 MIGRATING：等原主 ReportShardFlushed")
                            : "代次不匹配、状态不允许或目标节点不可用");
            observer.onNext(builder.build());
            observer.onCompleted();
        } catch (IllegalArgumentException e) {
            observer.onError(Status.INVALID_ARGUMENT.withDescription(e.getMessage()).asRuntimeException());
        } catch (RuntimeException e) {
            observer.onError(Status.INTERNAL.withDescription("SwitchoverShard 失败：" + e.getMessage())
                    .withCause(e).asRuntimeException());
        }
    }

    /**
     * 交接对账不通过：把这一组退回给交接前的持有者。
     *
     * <p><b>为什么由新主发起</b>：只有它知道自己拿到的状态与摘要对不上。退回后代次再 +1，
     * 原主会在下一次「拿指派」时重新装载 —— 数据在它那边是已刷库且自洽的。
     */
    private void revertHandoff(DynamicMessage request, StreamObserver<DynamicMessage> observer) {
        try {
            Descriptors.Descriptor descriptor = request.getDescriptorForType();
            ShardKey key = keyOf(request);
            long expectedEpoch = (Long) request.getField(WarZoneProto.field(descriptor, "expected_epoch"));
            String nodeId = (String) request.getField(WarZoneProto.field(descriptor, "node_id"));
            String reason = (String) request.getField(WarZoneProto.field(descriptor, "reason"));
            Optional<ShardLease> reverted = leases.revertHandoff(key, expectedEpoch, clockMs.getAsLong());
            // 退回同样是一次改主：方案必须跟着退回，否则流量会一直打给对账失败的新主。
            String republishNote = reverted.isPresent()
                    ? republishFailure(key, reverted.get(), "system:handoff-revert")
                    : "";
            Descriptors.Descriptor response = WarZoneProto.revertHandoffResponse();
            observer.onNext(DynamicMessage.newBuilder(response)
                    .setField(WarZoneProto.field(response, "accepted"), reverted.isPresent())
                    .setField(WarZoneProto.field(response, "owner_epoch"),
                            reverted.map(ShardLease::ownerEpoch).orElse(expectedEpoch))
                    .setField(WarZoneProto.field(response, "owner_node_id"),
                            reverted.map(ShardLease::ownerNodeId).orElse(""))
                    .setField(WarZoneProto.field(response, "message"), reverted.isPresent()
                            ? ("已退回给交接前的持有者（发起方 " + nodeId + "，原因：" + reason + "）"
                                    + republishNote)
                            : "代次不匹配或没有可回退的原主（可能已被别的路径接管）")
                    .build());
            observer.onCompleted();
        } catch (IllegalArgumentException e) {
            observer.onError(Status.INVALID_ARGUMENT.withDescription(e.getMessage()).asRuntimeException());
        } catch (RuntimeException e) {
            observer.onError(Status.INTERNAL.withDescription("RevertShardHandoff 失败：" + e.getMessage())
                    .withCause(e).asRuntimeException());
        }
    }

    /**
     * 改主之后把承载方案对齐到新的 (owner, epoch)。
     *
     * <p><b>为什么控制面必须自己重发</b>：游戏服的路由表来自方案（{@code OwnerNodeId + OwnerEpoch}），
     * 不是来自租约。只改租约的话，旧主会一直收到请求并回 {@code NOT_OWNER}，游戏服刷新后读到的
     * 仍是旧方案 —— 表现为「切主成功但流量永远回不来」。
     *
     * @return 成功时为空串；失败时返回要拼进响应的说明（不能假装切主完全成功）
     */
    private String republishFailure(ShardKey key, ShardLease lease, String operator) {
        Optional<PlacementPublishResult> republished = publisher.republishOwner(key, lease.ownerNodeId(),
                lease.ownerEpoch(), operator);
        if (republished.isPresent() && republished.get().placementVersion() > 0) {
            return "";
        }
        return "；但承载方案重发失败（" + (republished.isEmpty() ? "方案不存在或组不在方案里"
                : republished.get().reason()) + "）：游戏服路由不会自动刷新";
    }
    private static ShardKey keyOf(DynamicMessage request) {
        Descriptors.Descriptor descriptor = request.getDescriptorForType();
        return new ShardKey(
                (String) request.getField(WarZoneProto.field(descriptor, "purpose")),
                (Long) request.getField(WarZoneProto.field(descriptor, "snapshot_version")),
                (Integer) request.getField(WarZoneProto.field(descriptor, "group_index")));
    }
}
