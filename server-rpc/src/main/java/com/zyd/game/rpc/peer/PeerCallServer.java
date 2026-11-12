package com.zyd.game.rpc.peer;

import java.util.Map;
import java.util.Objects;

import com.google.protobuf.ByteString;
import com.google.protobuf.Descriptors;
import com.google.protobuf.DynamicMessage;

import io.grpc.ServerServiceDefinition;
import io.grpc.stub.ServerCalls;
import io.grpc.stub.StreamObserver;

/**
 * <b>通用互调服务端</b>：把请求按 {@code operation} 分发给注册的处理器。
 *
 * <p><b>它不认识任何业务概念</b>：不校验版本、不路由战区、不认识服号 —— 那些都是处理器（或处理器前面的
 * 路由包装）的事。所以 mainserver、跨服、GM 都可以用它：注册什么操作，就提供什么能力。
 *
 * <p><b>五种结论</b>：
 * <ul>
 *   <li>{@code OK}：处理器成功；</li>
 *   <li>{@code REJECTED}：处理器主动拒绝（{@link PeerCallRejectedException} 的原因码原样带回）；</li>
 *   <li>{@code UNSUPPORTED}：没注册这个操作（消息里列出已知操作）；</li>
 *   <li>{@code INVALID_ARGUMENT}：请求缺 operation；</li>
 *   <li>{@code FAILED}：处理器抛其它异常（消息里带类型与原因，堆栈留在服务端日志）。</li>
 * </ul>
 *
 * <p><b>并发</b>：无状态（处理器表不可变）；处理器自身必须线程安全。
 */
public final class PeerCallServer {

    private final Map<String, PeerCallHandler> handlers;

    /**
     * @param handlers 操作名 → 处理器（可以为空：所有请求回 {@code UNSUPPORTED}）
     */
    public PeerCallServer(Map<String, PeerCallHandler> handlers) {
        this.handlers = Map.copyOf(Objects.requireNonNull(handlers, "handlers"));
    }

    /** 绑定成服务定义（由 {@code RpcServer} 挂到端口上）。 */
    public ServerServiceDefinition bind() {
        return ServerServiceDefinition.builder(PeerMethods.SERVICE_NAME)
                .addMethod(PeerMethods.CALL, ServerCalls.asyncUnaryCall(this::call))
                .build();
    }

    /** 已注册的操作名（诊断用；顺序不定）。 */
    public java.util.Set<String> operations() {
        return handlers.keySet();
    }

    private void call(DynamicMessage request, StreamObserver<DynamicMessage> observer) {
        try {
            Descriptors.Descriptor descriptor = request.getDescriptorForType();
            String operation = (String) request.getField(PeerProto.field(descriptor, "operation"));
            Map<String, String> context = PeerMaps.read(request,
                    PeerProto.field(descriptor, "context"));
            ByteString payload = (ByteString) request.getField(PeerProto.field(descriptor, "payload"));

            if (operation.isBlank()) {
                reply(observer, PeerStatus.INVALID_ARGUMENT, "", new byte[0], "operation 不能为空", Map.of());
                return;
            }
            PeerCallHandler handler = handlers.get(operation);
            if (handler == null) {
                reply(observer, PeerStatus.UNSUPPORTED, "", new byte[0],
                        "本进程没有注册操作「" + operation + "」（已知：" + handlers.keySet() + "）", Map.of());
                return;
            }

            PeerResult result;
            try {
                result = handler.handle(new PeerCall(operation, context, payload.toByteArray()));
            } catch (PeerCallRejectedException e) {
                // 拒绝是有明确原因的结论：原因码与回填元信息原样带回，调用方据此决定动作。
                reply(observer, PeerStatus.REJECTED, e.reason(), new byte[0], e.getMessage(), e.context());
                return;
            } catch (Exception e) {
                // 堆栈留在服务端日志里；跨进程传堆栈既没用又可能泄漏内部结构。
                reply(observer, PeerStatus.FAILED, "", new byte[0],
                        "处理器失败：" + e.getClass().getSimpleName() + " - " + e.getMessage(), Map.of());
                return;
            }
            if (result == null) {
                // 契约要求返回空结果；返回 null 是写错了，不能静默当成空负载（那会让调用方以为成功）。
                reply(observer, PeerStatus.FAILED, "", new byte[0], "处理器返回了 null（契约要求返回 PeerResult）",
                        Map.of());
                return;
            }
            reply(observer, PeerStatus.OK, "", result.payload(), "ok", result.context());
        } catch (RuntimeException e) {
            observer.onError(io.grpc.Status.INTERNAL
                    .withDescription("Call 失败：" + e.getClass().getSimpleName() + " - " + e.getMessage())
                    .withCause(e)
                    .asRuntimeException());
        }
    }

    private static void reply(StreamObserver<DynamicMessage> observer, PeerStatus status, String reason, byte[] payload,
                              String message, Map<String, String> context) {
        Descriptors.Descriptor replyDescriptor = PeerProto.callReply();
        DynamicMessage.Builder builder = DynamicMessage.newBuilder(replyDescriptor)
                .setField(PeerProto.field(replyDescriptor, "status"),
                        PeerProto.status(replyDescriptor, status.name()))
                .setField(PeerProto.field(replyDescriptor, "reason"), reason)
                .setField(PeerProto.field(replyDescriptor, "payload"), ByteString.copyFrom(payload))
                .setField(PeerProto.field(replyDescriptor, "message"), message);
        PeerMaps.write(builder, PeerProto.field(replyDescriptor, "context"), context);
        observer.onNext(builder.build());
        observer.onCompleted();
    }
}
