package com.zyd.game.gameserver.peer;

import java.util.Optional;

/**
 * <b>「配置刷新广播」的进程级持有者</b>：由 {@code EngineRuntimeExtension} 在启动期装、关闭期拆，
 * GM 命令通过它拿到发起广播的能力。
 *
 * <p><b>为什么需要一个持有者，而不是把实例挂到扩展上</b>：{@code ServerContext} 没有
 * 「按类型取扩展实例」的能力（见 {@code EngineRuntimeExtension} 的类注释），
 * 而 GM 处理器是在 {@code AdminCommandDispatcher} 里静态建的 —— 它拿不到那个扩展对象。
 * 与 {@code CrossServerRuntime} / {@code UserRuntime} 同一套做法。
 *
 * <p><b>为什么是 {@link Optional} 而不是「没装就抛」</b>：广播是<b>可选能力</b>
 * （单服部署不配它就是没有）。GM 命令要能回一句「没启用」，而不是让运维看到一条没有上下文的 NPE。
 * 这与 {@code AdminSupport.NOT_INSTALLED} 的取舍不同：那个是「必须有却没装」，
 * 这里是「可以没有」。
 *
 * <p><b>并发</b>：{@code volatile} 字段；安装/拆除在启动与关闭线程上各一次，
 * 读路径无锁。重复安装抛 —— 与引擎「同一进程只能启动一次」同一条判据。
 */
public final class ReloadBroadcastRuntime {

    private static volatile ReloadBroadcast current;

    private ReloadBroadcastRuntime() {
    }

    /**
     * 安装。
     *
     * @throws IllegalStateException 已经装过（说明有人绕过了生命周期）
     */
    public static void install(ReloadBroadcast broadcast) {
        if (broadcast == null) {
            throw new IllegalArgumentException("broadcast 不能为 null：没配置就别调 install");
        }
        if (current != null) {
            throw new IllegalStateException("<ReloadBroadcastRuntime> 已经安装过："
                    + "广播能力是进程级单例，重复安装说明有人绕过了 EngineRuntimeExtension 的生命周期");
        }
        current = broadcast;
    }

    /** 当前实例；未配置广播时为空。 */
    public static Optional<ReloadBroadcast> current() {
        return Optional.ofNullable(current);
    }

    /** 拆除（幂等）。 */
    public static void uninstall() {
        current = null;
    }
}
