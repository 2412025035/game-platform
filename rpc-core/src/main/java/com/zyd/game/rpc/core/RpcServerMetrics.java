package com.zyd.game.rpc.core;

import java.util.concurrent.TimeUnit;

import io.grpc.ForwardingServerCall;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;

/**
 * 服务端计数：每次入站调用结束时把「方法 + 状态码 + 耗时」写进 {@link RpcMetrics}。
 *
 * <p><b>为什么在服务端也记</b>：客户端看不到「调用方在超时后才失败、而服务端其实已经处理完」
 * 这类情况；服务端记的是<b>实际处理结果</b>。两边按同一键口径，对比即可判断问题在哪一侧。
 *
 * <p><b>为什么在 {@code close()} 里记而不是在 {@code startCall} 里</b>：只有 {@code close}
 * 才知道最终状态（处理器的异常也会走到这里）；提前记会把失败都记成成功。
 *
 * <p><b>并发</b>：每个调用一个独立的转发对象，计数落在共享的 {@link RpcMetrics}。
 */
final class RpcServerMetrics implements ServerInterceptor {

    @Override
    public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(ServerCall<ReqT, RespT> call, Metadata headers,
                                                                 ServerCallHandler<ReqT, RespT> next) {
        String method = call.getMethodDescriptor().getServiceName() + "/"
                + call.getMethodDescriptor().getBareMethodName();
        long startNanos = System.nanoTime();
        ServerCall<ReqT, RespT> forwarding = new ForwardingServerCall.SimpleForwardingServerCall<ReqT, RespT>(call) {
            @Override
            public void close(Status status, Metadata trailers) {
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
                RpcMetrics.INSTANCE.record(method, elapsedMs, status.isOk() ? null : status.getCode().name());
                super.close(status, trailers);
            }
        };
        return next.startCall(forwarding, headers);
    }
}
