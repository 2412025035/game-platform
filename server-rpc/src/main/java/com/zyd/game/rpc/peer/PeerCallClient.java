package com.zyd.game.rpc.peer;

import java.util.Map;
import java.util.Objects;

import com.google.protobuf.ByteString;
import com.google.protobuf.Descriptors;
import com.google.protobuf.DynamicMessage;
import com.zyd.game.rpc.core.RpcChannel;

/**
 * <b>通用互调客户端</b>：把一次「有名字的操作」发给对端，拿回结论。
 *
 * <p><b>方向无关</b>：mainserver 调跨服、跨服调 mainserver、GM 调 mainserver 都用它 ——
 * 谁提供服务由对端注册了哪些 {@code operation} 决定，客户端不需要知道对端是什么角色。
 *
 * <p><b>它只做「发一条、解一条」</b>：不重试、不缓存、不判断业务语义。
 * 重试策略必须由调用方定 —— 跨服/跨进程操作可能不幂等（发奖、扣资源），
 * 自动重试会让一次超时变成两次副作用。
 *
 * <p><b>「拿到了结论」与「没拿到结论」分开</b>：
 * 服务端给的结论走 {@link PeerCallReply}（{@code OK} / {@code REJECTED} / {@code UNSUPPORTED} /
 * {@code INVALID_ARGUMENT} / {@code FAILED}）；传输故障（{@code UNAVAILABLE} /
 * {@code DEADLINE_EXCEEDED}）<b>照常抛</b> {@code StatusRuntimeException}。
 * 两者的重试与告警口径完全不同，不能折成一种。
 *
 * <p><b>并发</b>：{@link RpcChannel} 线程安全，本类无状态，可跨线程共享；{@link #close()} 由创建方调用。
 */
public final class PeerCallClient implements AutoCloseable {

    private final RpcChannel channel;

    private PeerCallClient(RpcChannel channel) {
        this.channel = channel;
    }

    /**
     * @param host       对端地址
     * @param port       对端 gRPC 端口
     * @param deadlineMs 单次调用超时；必须为正（不提供「无限等」）
     */
    public static PeerCallClient connect(String host, int port, long deadlineMs) {
        return new PeerCallClient(RpcChannel.connect(host, port, deadlineMs));
    }

    /** 发一次不带上下文与负载的调用（诊断常用）。 */
    public PeerCallReply call(String operation) {
        return call(operation, Map.of(), new byte[0]);
    }

    /**
     * 发一次互调调用。
     *
     * @param operation 操作名（对端注册表的键）
     * @param context   上下文（调用方 / 用途 / 钉的版本 / 发起服……由对端解释）；{@code null} 视为空
     * @param payload   负载；{@code null} 视为空
     * @return 对端的结论
     * @throws io.grpc.StatusRuntimeException 传输故障（没拿到结论）
     */
    public PeerCallReply call(String operation, Map<String, String> context, byte[] payload) {
        Objects.requireNonNull(operation, "operation");
        Descriptors.Descriptor requestDescriptor = PeerProto.callRequest();
        DynamicMessage.Builder builder = DynamicMessage.newBuilder(requestDescriptor)
                .setField(PeerProto.field(requestDescriptor, "operation"), operation)
                .setField(PeerProto.field(requestDescriptor, "payload"),
                        ByteString.copyFrom(payload == null ? new byte[0] : payload));
        PeerMaps.write(builder, PeerProto.field(requestDescriptor, "context"),
                context == null ? Map.of() : context);
        return parse(channel.call(PeerMethods.CALL, builder.build()));
    }

    private static PeerCallReply parse(DynamicMessage reply) {
        Descriptors.Descriptor descriptor = reply.getDescriptorForType();
        Descriptors.EnumValueDescriptor statusValue = (Descriptors.EnumValueDescriptor) reply.getField(
                PeerProto.field(descriptor, "status"));
        ByteString payload = (ByteString) reply.getField(PeerProto.field(descriptor, "payload"));
        return new PeerCallReply(PeerStatus.valueOf(statusValue.getName()),
                (String) reply.getField(PeerProto.field(descriptor, "reason")),
                payload.toByteArray(),
                (String) reply.getField(PeerProto.field(descriptor, "message")),
                PeerMaps.read(reply, PeerProto.field(descriptor, "context")));
    }

    @Override
    public void close() {
        channel.close();
    }
}
