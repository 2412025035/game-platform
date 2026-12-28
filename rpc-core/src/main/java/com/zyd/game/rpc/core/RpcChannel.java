package com.zyd.game.rpc.core;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import com.google.common.util.concurrent.ListenableFuture;
import com.google.protobuf.DynamicMessage;

import io.grpc.CallOptions;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.MethodDescriptor;
import io.grpc.Status;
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

    /** 每条通道默认的下游在途预算，超出时同步调用在虚拟线程上等待许可。 */
    public static final int DEFAULT_MAX_IN_FLIGHT = 256;

    private final ManagedChannel channel;
    private final long deadlineMs;
    private final int maxInFlight;
    private final Semaphore inFlight;

    private RpcChannel(ManagedChannel channel, long deadlineMs, int maxInFlight) {
        this.channel = channel;
        this.deadlineMs = deadlineMs;
        this.maxInFlight = maxInFlight;
        this.inFlight = new Semaphore(maxInFlight);
    }

    public static RpcChannel connect(String host, int port, long deadlineMs) {
        return connect(host, port, deadlineMs, DEFAULT_MAX_IN_FLIGHT);
    }

    public static RpcChannel connect(String host, int port, long deadlineMs, int maxInFlight) {
        if (deadlineMs <= 0) {
            throw new IllegalArgumentException("deadlineMs 必须为正：不提供「无限等」的默认值，"
                    + "否则服务端卡住时调用方线程会一直挂着且没有日志");
        }
        if (maxInFlight <= 0) {
            throw new IllegalArgumentException("maxInFlight 必须为正：" + maxInFlight);
        }
        return new RpcChannel(ManagedChannelBuilder.forAddress(host, port).usePlaintext().build(), deadlineMs,
                maxInFlight);
    }

    /**
     * 一次 unary 调用（失败抛 {@link io.grpc.StatusRuntimeException}，由调用方决定怎么映射）。
     *
     * <p><b>只在虚拟线程上下文调用</b>：{@code blockingUnaryCall} 会挂起当前线程；JDK 25 虚拟线程
     * 挂起会解绑载体线程，而平台线程（如 Netty event loop / 定时调度线程）会被占住。
     * 非虚拟线程调用会被 {@link BlockingGuard} 记录（默认 WARN，测试可断言）。需要非阻塞时用
     * {@link #callAsync}。
     */
    public DynamicMessage call(MethodDescriptor<DynamicMessage, DynamicMessage> method, DynamicMessage request) {
        BlockingGuard.check("RpcChannel.call " + methodName(method));
        long startNanos = System.nanoTime();
        boolean acquired = false;
        try {
            acquired = acquire(method);
            long remainingMs = Math.max(1L, deadlineMs - elapsedMs(startNanos));
            DynamicMessage reply = ClientCalls.blockingUnaryCall(channel, method,
                    CallOptions.DEFAULT.withDeadlineAfter(remainingMs, TimeUnit.MILLISECONDS), request);
            RpcMetrics.INSTANCE.record(methodName(method), elapsedMs(startNanos), null);
            return reply;
        } catch (StatusRuntimeException e) {
            // 失败也记耗时与状态码：DEADLINE_EXCEEDED 与 UNAVAILABLE 必须能分开看。
            RpcMetrics.INSTANCE.record(methodName(method), elapsedMs(startNanos), e.getStatus().getCode().name());
            throw e;
        } finally {
            if (acquired) {
                inFlight.release();
            }
        }
    }

    private boolean acquire(MethodDescriptor<?, ?> method) {
        try {
            if (inFlight.tryAcquire(deadlineMs, TimeUnit.MILLISECONDS)) {
                return true;
            }
            throw Status.DEADLINE_EXCEEDED
                    .withDescription("下游在途预算耗尽: " + methodName(method) + " maxInFlight=" + maxInFlight)
                    .asRuntimeException();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw Status.CANCELLED.withDescription("等待下游在途预算时被取消").withCause(e).asRuntimeException();
        }
    }

    /**
     * 一次 unary 异步调用：立即返回 future，不阻塞调用线程。
     *
     * <p>保留同一个 deadline；只给必须非阻塞的上下文（Netty event loop 回调、无虚拟线程的扩展点、
     * 并行扇出编排）使用。回调里只做非阻塞操作，或将结果交回虚拟线程执行器。
     * 失败时 future 以 {@link StatusRuntimeException} 异常完成，并同样登记指标。
     *
     * @param method  方法描述符
     * @param request 请求消息
     * @return 应答 future
     */
    public CompletableFuture<DynamicMessage> callAsync(MethodDescriptor<DynamicMessage, DynamicMessage> method,
                                                       DynamicMessage request) {
        long startNanos = System.nanoTime();
        if (!inFlight.tryAcquire()) {
            StatusRuntimeException error = Status.RESOURCE_EXHAUSTED
                    .withDescription("下游在途预算耗尽: " + methodName(method))
                    .asRuntimeException();
            RpcMetrics.INSTANCE.record(methodName(method), elapsedMs(startNanos),
                    error.getStatus().getCode().name());
            return CompletableFuture.failedFuture(error);
        }
        CompletableFuture<DynamicMessage> result = new CompletableFuture<>();
        ListenableFuture<DynamicMessage> call;
        try {
            CallOptions options = CallOptions.DEFAULT.withDeadlineAfter(deadlineMs, TimeUnit.MILLISECONDS);
            call = ClientCalls.futureUnaryCall(channel.newCall(method, options), request);
        } catch (Throwable t) {
            inFlight.release();
            RpcMetrics.INSTANCE.record(methodName(method), elapsedMs(startNanos), t.getClass().getSimpleName());
            throw t;
        }
        call.addListener(() -> {
            try {
                DynamicMessage reply = call.get();
                RpcMetrics.INSTANCE.record(methodName(method), elapsedMs(startNanos), null);
                result.complete(reply);
            } catch (ExecutionException e) {
                Throwable cause = e.getCause() == null ? e : e.getCause();
                if (cause instanceof StatusRuntimeException sre) {
                    RpcMetrics.INSTANCE.record(methodName(method), elapsedMs(startNanos),
                            sre.getStatus().getCode().name());
                } else {
                    RpcMetrics.INSTANCE.record(methodName(method), elapsedMs(startNanos),
                            cause.getClass().getSimpleName());
                }
                result.completeExceptionally(cause);
            } catch (Throwable t) {
                result.completeExceptionally(t);
            } finally {
                inFlight.release();
            }
        }, Runnable::run);
        return result;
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