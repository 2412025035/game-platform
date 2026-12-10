package com.zyd.game.gameserver.peer;

import java.util.Optional;

/**
 * <b>「按用户投递」的进程级持有者</b>：启动期由 {@code EngineRuntimeExtension} 装，
 * 关闭期拆；GM 命令通过它拿到出站投递能力。
 *
 * <p><b>为什么需要持有者</b>：GM 处理器在 {@code AdminCommandDispatcher} 里静态建，
 * 拿不到运行时扩展对象（{@code ServerContext} 没有「按类型取扩展实例」的能力）。
 * 与 {@link ReloadBroadcastRuntime} 同一套做法。
 *
 * <p><b>为什么未配置时也装一个「只问本地」的实例，而不是留空</b>：GM 的显式 user id
 * 在任何部署下都走<b>同一条</b>投递路径（本地优先 → 候选对端），区别只在候选为空。
 * 两条路径（有配置走投递器、没配置走本地直调）会让「本地优先」的语义在两种部署下不一致。
 *
 * <p><b>并发</b>：{@code volatile} 字段；安装/拆除在启动与关闭线程上各一次，读路径无锁。
 * 重复安装抛 —— 与引擎「同一进程只能启动一次」同一条判据。
 */
public final class UserCallRuntime {

    private static volatile UserCallDispatcher current;

    private UserCallRuntime() {
    }

    /**
     * 安装。
     *
     * @throws IllegalArgumentException 为 null
     * @throws IllegalStateException    已经装过（说明有人绕过了生命周期）
     */
    public static void install(UserCallDispatcher dispatcher) {
        if (dispatcher == null) {
            throw new IllegalArgumentException("dispatcher 不能为 null：没配置就装 localOnly 实例");
        }
        if (current != null) {
            throw new IllegalStateException("<UserCallRuntime> 已经安装过："
                    + "投递能力是进程级单例，重复安装说明有人绕过了 EngineRuntimeExtension 的生命周期");
        }
        current = dispatcher;
    }

    /** 当前实例；进程尚未启动完成时为空。 */
    public static Optional<UserCallDispatcher> current() {
        return Optional.ofNullable(current);
    }

    /** 拆除（幂等）。 */
    public static void uninstall() {
        current = null;
    }
}
