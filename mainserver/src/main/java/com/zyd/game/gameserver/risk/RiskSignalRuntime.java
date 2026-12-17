package com.zyd.game.gameserver.risk;

/**
 * <b>采集器的进程级持有者</b>：启动期由组合根安装，运行期只读。
 *
 * <h2>为什么需要它</h2>
 * 守卫（分发器线程）与模块入口（如白名单判定）都要往同一个采集器里记，
 * 但它们是不同的对象、在不同的调用点。放在进程级入口，两边读同一份，不需要互相持有引用。
 *
 * <h2>默认值</h2>
 * 未安装时是「不采集」：整个热路径只有一次 volatile 字段读 + 一个 {@code null} 判断，
 * 没配采集的部署不会为埋点付出任何代价。
 *
 * <p><b>并发</b>：{@code volatile} 引用，读无锁；安装/拆除只在启动与关闭线程上各一次。
 */
public final class RiskSignalRuntime {

    private static volatile RiskSignalRecorder recorder = RiskSignalRecorder.disabled();

    private RiskSignalRuntime() {
    }

    /**
     * 安装（启动期一次）。
     *
     * @param value 采集器；{@code null} 恢复为不采集
     */
    public static void install(RiskSignalRecorder value) {
        recorder = value == null ? RiskSignalRecorder.disabled() : value;
    }

    /** 当前采集器（永远非 {@code null}）。 */
    public static RiskSignalRecorder recorder() {
        return recorder;
    }

    /** 当前是否启用采集。 */
    public static boolean enabled() {
        return recorder.enabled();
    }

    /** 恢复默认（关服/用例）。 */
    public static void uninstall() {
        recorder = RiskSignalRecorder.disabled();
    }
}
