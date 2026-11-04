package com.zyd.game.rpc.warzone;

import com.google.protobuf.Descriptors;
import com.google.protobuf.DynamicMessage;
import com.zyd.game.misc.warzone.PartitionPlan;
import com.zyd.game.misc.warzone.publish.PublishMode;
import com.zyd.game.misc.warzone.publish.PublishResult;
import com.zyd.game.misc.warzone.publish.WarZonePublicationService;

import io.grpc.ServerServiceDefinition;
import io.grpc.Status;
import io.grpc.stub.ServerCalls;
import io.grpc.stub.StreamObserver;

/**
 * 写面的服务端：把 {@link WarZonePublicationService#publish} 暴露成 gRPC 方法。
 *
 * <p><b>与自动周期任务共用同一个入口</b>：本类直接调发布服务，不另写校验 ——
 * 否则「人工提前指定」这条会绕过「拆合服单元」之类的校验（§8.4 明确禁止）。
 *
 * <p><b>什么算 gRPC 错误、什么算正常返回</b>：
 * <ul>
 *   <li>{@code INVALID_ARGUMENT}：参数非法（空 purpose / 空 operator / 用途不一致 / 生效区间非法）；</li>
 *   <li><b>正常返回</b>：乐观锁冲突（{@code published=false} + 当前修订号）。冲突是<b>预期结果</b>，
 *       调用方要重新读一遍再合并，不是故障 —— 做成错误会让客户端重试同一份过期请求。</li>
 * </ul>
 *
 * <p><b>并发</b>：gRPC 线程池并发进入；发布服务契约要求实现线程安全。
 */
public final class WarZonePublishService {

    private final WarZonePublicationService publication;

    public WarZonePublishService(WarZonePublicationService publication) {
        this.publication = publication;
    }

    /** 绑定成服务定义（由 {@code RpcServer} 挂到端口上）。 */
    public ServerServiceDefinition bind() {
        return ServerServiceDefinition.builder(WarZoneMethods.PUBLISH_SERVICE_NAME)
                .addMethod(WarZoneMethods.PUBLISH, ServerCalls.asyncUnaryCall(this::publish))
                .build();
    }

    private void publish(DynamicMessage request, StreamObserver<DynamicMessage> observer) {
        try {
            Descriptors.Descriptor descriptor = request.getDescriptorForType();
            String purpose = (String) request.getField(WarZoneProto.field(descriptor, "purpose"));
            String operator = (String) request.getField(WarZoneProto.field(descriptor, "operator"));
            long expectedRevision = (Long) request.getField(
                    WarZoneProto.field(descriptor, "expected_revision"));
            if (purpose.isBlank()) {
                observer.onError(Status.INVALID_ARGUMENT.withDescription("purpose 不能为空").asRuntimeException());
                return;
            }
            if (operator.isBlank()) {
                observer.onError(Status.INVALID_ARGUMENT
                        .withDescription("operator 不能为空：发布记录要能回答「是谁改的」").asRuntimeException());
                return;
            }

            PartitionPlan plan = WarZonePublishCodec.toPlan(request);
            if (!plan.purpose().equals(purpose)) {
                observer.onError(Status.INVALID_ARGUMENT
                        .withDescription("purpose 与 snapshot.purpose 不一致：" + purpose + " vs " + plan.purpose())
                        .asRuntimeException());
                return;
            }
            long fromMs = (Long) request.getField(WarZoneProto.field(descriptor, "effective_from_ms"));
            long toMs = (Long) request.getField(WarZoneProto.field(descriptor, "effective_to_ms"));
            boolean force = (Boolean) request.getField(WarZoneProto.field(descriptor, "force"));

            PublishResult result;
            try {
                result = publication.publish(purpose, plan, fromMs, toMs, expectedRevision, operator,
                        force ? PublishMode.FORCE : PublishMode.NORMAL);
            } catch (IllegalArgumentException e) {
                // 生效区间衔接非法（倒填历史 / 同一时刻两个版本）、或未声明的同期强改 —— 都是调用方参数问题。
                observer.onError(Status.INVALID_ARGUMENT.withDescription(e.getMessage()).asRuntimeException());
                return;
            }

            Descriptors.Descriptor response = WarZoneProto.publishResponse();
            observer.onNext(DynamicMessage.newBuilder(response)
                    .setField(WarZoneProto.field(response, "published"), result.published())
                    .setField(WarZoneProto.field(response, "revision"), result.revision())
                    .setField(WarZoneProto.field(response, "snapshot_version"), result.snapshotVersion())
                    .setField(WarZoneProto.field(response, "reason"), result.reason())
                    .build());
            observer.onCompleted();
        } catch (RuntimeException e) {
            observer.onError(Status.INTERNAL
                    .withDescription("PublishWarZone 失败：" + e.getClass().getSimpleName() + " - " + e.getMessage())
                    .withCause(e)
                    .asRuntimeException());
        }
    }
}