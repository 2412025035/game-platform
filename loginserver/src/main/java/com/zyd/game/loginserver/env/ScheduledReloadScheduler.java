package com.zyd.game.loginserver.env;

import com.zyd.game.misc.config.ReloadScheduler;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * 基于单线程调度器的 {@link ReloadScheduler} 实现（每个环境一个实例）。
 *
 * <p>线程为守护线程，环境关闭时 {@link #shutdown()} 终止调度。
 */
public final class ScheduledReloadScheduler implements ReloadScheduler {

    private final ScheduledExecutorService executor;
    private volatile boolean closed;

    public ScheduledReloadScheduler(int envId) {
        this.executor = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "login-env-" + envId + "-config-reload");
            thread.setDaemon(true);
            return thread;
        });
    }

    @Override
    public Handle scheduleWithFixedDelay(Runnable task, long periodSeconds) {
        if (periodSeconds <= 0) {
            throw new IllegalArgumentException("periodSeconds 必须 > 0：" + periodSeconds);
        }
        if (closed) {
            throw new IllegalStateException("配置刷新调度器已关闭");
        }
        ScheduledFuture<?> future = executor.scheduleWithFixedDelay(() -> {
            try {
                task.run();
            } catch (RuntimeException e) {
                // 任务体自行处理异常；这里兜底避免后续周期被终止。
                org.slf4j.LoggerFactory.getLogger(getClass())
                        .warn("配置刷新任务异常（后续周期继续）", e);
            }
        }, periodSeconds, periodSeconds, TimeUnit.SECONDS);
        return () -> future.cancel(false);
    }

    /**
     * 关闭调度器；幂等。
     */
    public void shutdown() {
        closed = true;
        executor.shutdownNow();
    }
}
