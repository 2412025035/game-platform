package com.zyd.game.rpc.core;

import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

/**
 * <b>阻塞调用守卫</b>：检测同步 RPC（{@link RpcChannel#call}）是否在平台线程上被调用。
 *
 * <p>线程模型约定：同步等待只允许发生在虚拟线程上（挂起会解绑载体线程）；平台线程
 * （Netty event loop、{@code ScheduledExecutorService} 调度线程等）上的阻塞会占住载体/调度资源。
 * 默认行为是记一条 WARN；测试或诊断环境可以用 {@link #setHandler} 安装断言 / 记录处理器，
 * 让违规在用例里直接暴露。
 *
 * <p><b>并发</b>：处理器为 {@code volatile} 引用，可从任意线程读取。
 */
public final class BlockingGuard {

    private static final Logger LOG = System.getLogger(BlockingGuard.class.getName());

    /**
     * 违规处理策略。
     */
    @FunctionalInterface
    public interface ViolationHandler {
        /**
         * @param where  调用点描述（如 {@code RpcChannel.call service/method}）
         * @param thread 违规线程
         */
        void onBlockingCall(String where, Thread thread);
    }

    private static final ViolationHandler WARN_HANDLER = (where, thread) ->
            LOG.log(Level.WARNING, "阻塞 RPC 调用发生在平台线程上: " + where
                    + " thread=" + thread.getName() + "（同步 call 只应在虚拟线程调用，或改用 callAsync）");

    private static final AtomicReference<ViolationHandler> HANDLER = new AtomicReference<>(WARN_HANDLER);

    private BlockingGuard() {
    }

    /**
     * 检查当前线程；是虚拟线程直接放行，否则交给已安装的处理器。
     *
     * @param where 调用点描述
     */
    public static void check(String where) {
        if (Thread.currentThread().isVirtual()) {
            return;
        }
        HANDLER.get().onBlockingCall(where, Thread.currentThread());
    }

    /**
     * 安装处理器（测试 / 诊断用）。传 {@code null} 恢复默认 WARN。
     *
     * @param handler 违规处理器
     */
    public static void setHandler(ViolationHandler handler) {
        HANDLER.set(handler == null ? WARN_HANDLER : Objects.requireNonNull(handler, "handler"));
    }

    /** 恢复默认 WARN 处理器。 */
    public static void reset() {
        HANDLER.set(WARN_HANDLER);
    }
}
