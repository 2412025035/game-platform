package com.zyd.game.rpc.core;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import io.grpc.Server;
import io.grpc.ServerInterceptor;
import io.grpc.ServerServiceDefinition;
import io.grpc.netty.NettyServerBuilder;

/**
 * 传输底座：起一个 gRPC 服务（netty 传输）。{@link #port()} 在 {@code port(0)} 时返回<b>实际</b>端口。
 *
 * <p><b>为什么可以绑多个服务定义</b>：一个进程常常同时提供读面与写面（受控发布角色既读又写）。
 * 让底座接受多个定义，调用方就不必为「同一端口挂两个服务」自己拼 {@code ServerBuilder}。
 *
 * <p><b>为什么用 {@code NettyServerBuilder} 而不是 {@code ServerBuilder.forPort}</b>：
 * 后者靠 ServiceLoader 找传输实现，类路径上有多个实现时选哪个不确定；本工程只有
 * {@code grpc-netty}（不带 shaded，避免同一份 netty 在 jar 里再来一份）。
 *
 * <p><b>关闭语义</b>：先 {@code shutdown()}（不再接新调用，等在途调用完成），超时才
 * {@code shutdownNow()}。直接 shutdownNow 会让「客户端已发出、服务端正在写回」的调用变成
 * 客户端 {@code UNAVAILABLE} —— 用例里表现为偶发失败，根因却是关闭顺序。
 */
public final class RpcServer implements AutoCloseable {

    private static final long SHUTDOWN_TIMEOUT_SECONDS = 5L;

    private final Server server;

    /**
     * 服务端任务执行器：每任务一条虚拟线程。
     *
     * <p>业务处理器（{@code CrossServerHost}/{@code PeerService}）内部允许同步等待 Actor / DB / Redis：
     * 在虚拟线程上等待会解绑载体线程，不占平台线程；不能用 {@code directExecutor()}，否则阻塞会回到
     * Netty event loop（平台线程）。
     */
    private final ExecutorService executor;

    private RpcServer(Server server, ExecutorService executor) {
        this.server = server;
        this.executor = executor;
    }

    /**
     * @param port        端口；{@code 0} = 由系统分配（用例用它，避免并行构建时端口冲突）
     * @param definitions 要挂上的服务定义（至少一个）
     */
    public static RpcServer start(int port, ServerServiceDefinition... definitions) {
        // 计数拦截器总是装上：它是观测，不改变调用语义（不像故障注入拦截器）。
        return startWithInterceptors(port, List.of(new RpcServerMetrics()), definitions);
    }

    /**
     * 带拦截器启动（鉴权、日志、故障注入都用这一条）。
     *
     * <p><b>为什么拦截器要显式传而不是藏在实现里</b>：拦截器会改变调用语义
     * （例如把响应吞掉来模拟「响应丢失」）。把它做成隐式的，用例就无法构造真实故障。
     *
     * @param interceptors 拦截器（按顺序生效）
     */
    public static RpcServer startWithInterceptors(int port, List<ServerInterceptor> interceptors,
                                                  ServerServiceDefinition... definitions) {
        if (definitions.length == 0) {
            throw new IllegalArgumentException("至少要挂一个服务定义：空服务对外表现为「端口开着但所有调用 UNIMPLEMENTED」");
        }
        ExecutorService executor = Executors.newThreadPerTaskExecutor(
                Thread.ofVirtual().name("grpc-server-", 0).factory());
        NettyServerBuilder builder = NettyServerBuilder.forPort(port).executor(executor);
        for (ServerInterceptor interceptor : interceptors) {
            builder.intercept(interceptor);
        }
        for (ServerServiceDefinition definition : definitions) {
            builder.addService(definition);
        }
        Server server;
        try {
            server = builder.build();
            server.start();
        } catch (IOException e) {
            executor.shutdownNow();
            throw new UncheckedIOException("gRPC 服务启动失败（端口 " + port + "）", e);
        } catch (RuntimeException e) {
            executor.shutdownNow();
            throw e;
        }
        return new RpcServer(server, executor);
    }

    /** 实际监听端口。 */
    public int port() {
        return server.getPort();
    }

    @Override
    public void close() {
        try {
            server.shutdown();
            try {
                if (!server.awaitTermination(SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                    server.shutdownNow();
                }
            } catch (InterruptedException e) {
                server.shutdownNow();
                Thread.currentThread().interrupt();
            }
        } finally {
            executor.shutdownNow();
        }
    }
}