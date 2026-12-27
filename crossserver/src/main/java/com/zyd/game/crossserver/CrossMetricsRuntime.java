package com.zyd.game.crossserver;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

/**
 * <b>跨服进程的指标持有者</b>（与 mainserver 的 {@code MetricsRuntime.current()} 同款）。
 *
 * <p><b>为什么用静态持有者</b>：玩法模块由 {@code ServiceLoader} 无参实例化，拿不到组合根对象；
 * {@code CrossServerBootstrap} 在建模块之前安装本进程的 {@link CrossServerMetrics}，
 * 模块构造时读取它。单测直接给模块构造参数注入指标，不依赖本持有者。
 */
public final class CrossMetricsRuntime {

    private static final AtomicReference<CrossServerMetrics> CURRENT = new AtomicReference<>();

    private CrossMetricsRuntime() {
    }

    public static void install(CrossServerMetrics metrics) {
        CURRENT.set(Objects.requireNonNull(metrics, "metrics"));
    }

    public static void uninstall(CrossServerMetrics metrics) {
        CURRENT.compareAndSet(metrics, null);
    }

    /** 当前已安装的指标；未安装返回 {@code null}（模块应退化为「只写日志」）。 */
    public static CrossServerMetrics currentOrNull() {
        return CURRENT.get();
    }
}
