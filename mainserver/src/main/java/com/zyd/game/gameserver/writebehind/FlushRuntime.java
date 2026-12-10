package com.zyd.game.gameserver.writebehind;

import java.util.Optional;

import com.zyd.game.misc.writebehind.FlushNotice;
import com.zyd.game.misc.writebehind.FlushRegistry;

/**
 * <b>刷库注册表的进程级持有者</b>：启动期装、关闭期拆；{@code print_info} 与 {@code reload_config}
 * 通过它读状态。
 *
 * <p><b>为什么要有这个类</b>：注册表由组合根（{@code EngineRuntimeExtension}）建，
 * 而管理命令在完全另一个包（{@code admin}）。让管理命令去认识组合根的内部字段，
 * 会把「谁负责装配」与「谁负责查询」混在一起；这里只暴露一个只读入口。
 *
 * <p><b>为什么未安装时返回空而不是抛</b>：管理命令在任何时刻都可能被调到（包括启动早期、
 * 没配任何 write-behind 模块的部署）。那时正确的答案是「没有在跑的刷库」，
 * 而不是一条让运维以为服务坏了的异常。
 *
 * <p><b>并发</b>：{@code volatile} 字段；安装/拆除在启动与关闭线程上各一次，读路径无锁。
 */
public final class FlushRuntime {

    private static volatile FlushRegistry registry;

    private FlushRuntime() {
    }

    /**
     * 安装（启动链调用一次）。
     *
     * @param value 注册表
     * @throws IllegalArgumentException 为 null
     * @throws IllegalStateException    已经装过（与引擎「同一进程只能启动一次」同一条判据）
     */
    public static void install(FlushRegistry value) {
        if (value == null) {
            throw new IllegalArgumentException("registry 不能为 null");
        }
        if (registry != null) {
            throw new IllegalStateException("<FlushRuntime> 已经安装过：刷库注册表是进程级单例，"
                    + "重复安装说明有人绕过了 EngineRuntimeExtension 的生命周期");
        }
        registry = value;
    }

    /** 拆除（幂等）。 */
    public static void uninstall() {
        registry = null;
    }

    /**
     * 取注册表。
     *
     * @return 未安装时为空（没配任何 write-behind 模块）
     */
    public static Optional<FlushRegistry> registry() {
        return Optional.ofNullable(registry);
    }

    /**
     * 一行状态（{@code print_info} / {@code reload_config} 用）。
     *
     * @return 未安装时是 {@code disabled}
     */
    public static String status() {
        FlushRegistry current = registry;
        return current == null ? "disabled" : current.status();
    }

    /**
     * 把积攒的通知按级别打日志。
     *
     * <p><b>为什么日志在这里打而不是在公共层</b>：{@code misc} 不绑定日志实现（既有边界），
     * 而「WARN 还是 INFO」是运维口径。这个方法就是那个转换点。
     */
    public static void logNotices() {
        FlushRegistry current = registry;
        if (current == null) {
            return;
        }
        for (FlushNotice notice : current.drainNotices()) {
            if (notice.warning()) {
                com.zyd.game.gameserver.log.MainLogger.defaultLog.warn("<Flush> {}", notice.message());
            } else {
                com.zyd.game.gameserver.log.MainLogger.defaultLog.info("<Flush> {}", notice.message());
            }
        }
    }
}
