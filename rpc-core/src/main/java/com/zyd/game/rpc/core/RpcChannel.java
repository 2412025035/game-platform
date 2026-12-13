package com.zyd.game.rpc.core;

import java.util.concurrent.TimeUnit;

import com.google.protobuf.DynamicMessage;

import io.grpc.CallOptions;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.MethodDescriptor;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.ClientCalls;

/**
 * 传输底座：一条到服务端的通道 + 统一的 deadline。
 *
 * <p><b>为什么不给「无限等」的默认值</b>：gRPC 的默认超时就是无限。没有 deadline 的调用在
 * 服务端卡住时会一直占着调用方线程，表现为「活动开始后某个节点整体不动」，而日志里没有任何错误。
 * 所以 {@code deadlineMs} 是必填参数，且必须为正。
 *
 * <p><b>明文是默认</b>：与仓库「加密能力默认关闭」的约定一致（传输 TLS 不写配置块 = 明文）。
 * 要 TLS 的部署自己换 {@code NettyChannelBuilder.useTransportSecurity}，而不是把默认改成加密 ——
 * 否则升级一次部署就会因为「少配一个证书路径」而起不来。
 *
 * <p><b>并发</b>：{@link ManagedChannel} 线程安全；{@link #close()} 之后不可再用。
 */
public final class RpcChannel implements AutoCloseable {

    private static final long CLOSE_TIMEOUT_SECONDS = 5L;

    private final ManagedChannel channel;
    private final long deadlineMs;

    private RpcChannel(ManagedChannel channel, long deadlineMs) {
        this.channel = channel;
        this.deadlineMs = deadlineMs;
    }

    public static RpcChannel connect(String host, int port, long deadlineMs) {
        if (deadlineMs <= 0) {
            throw new IllegalArgumentException("deadlineMs 必须为正：不提供「无限等」的默认值，"
                    + "否则服务端卡住时调用方线程会一直挂着且没有日志");
        }
        return new RpcChannel(ManagedChannelBuilder.forAddress(host, port).usePlaintext().build(), deadlineMs);
    }

    /** 一次 unary 调用（失败抛 {@link io.grpc.StatusRuntimeException}，由调用方决定怎么映射）。 */
    public DynamicMessage call(MethodDescriptor<DynamicMessage, DynamicMessage> method, DynamicMessage request) {
        long startNanos = System.nanoTime();
        try {
            DynamicMessage reply = ClientCalls.blockingUnaryCall(channel, method,
                    CallOptions.DEFAULT.withDeadlineAfter(deadlineMs, TimeUnit.MILLISECONDS), request);
            RpcMetrics.INSTANCE.record(methodName(method), elapsedMs(startNanos), null);
            return reply;
        } catch (StatusRuntimeException e) {
            // 失败也记耗时与状态码：DEADLINE_EXCEEDED 与 UNAVAILABLE 必须能分开看。
            RpcMetrics.INSTANCE.record(methodName(method), elapsedMs(startNanos), e.getStatus().getCode().name());
            throw e;
        }
    }

    private static String methodName(MethodDescriptor<?, ?> method) {
        return method.getServiceName() + "/" + method.getBareMethodName();
    }

    private static long elapsedMs(long startNanos) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
    }

    @Override
    public void close() {
        channel.shutdown();
        try {
            if (!channel.awaitTermination(CLOSE_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                channel.shutdownNow();
            }
        } catch (InterruptedException e) {
            channel.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}