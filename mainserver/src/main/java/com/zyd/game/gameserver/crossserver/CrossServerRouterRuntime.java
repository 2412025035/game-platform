package com.zyd.game.gameserver.crossserver;

import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 进程级的 {@link CrossServerRouterGateway} 持有者（与 {@link CrossServerRuntime} 同款）。
 *
 * <p><b>为什么用静态持有者</b>：业务与排障命令拿不到 {@code CrossServerRouterGatewayExtension} 实例
 * （{@code ServerContext} 没有暴露它），而它们需要「当前这台游戏服的跨服网关」。
 * 由该扩展在启停时安装/拆除，其余代码只读。
 *
 * <p><b>为什么只允许一个</b>：两个网关意味着两条刷新线程与两套路由表，调用方从哪一个拿到结论
 * 取决于注册顺序 —— 那正是「同一请求两次结论不同」的来源。
 */
public final class CrossServerRouterRuntime {

    private static volatile CrossServerRouterGateway current;

    /** 安装/拆除的互斥（禁用 {@code synchronized}：仓库全局约定）；读取走 volatile，无锁。 */
    private static final ReentrantLock LOCK = new ReentrantLock();

    private CrossServerRouterRuntime() {
    }

    /** 安装；已有实例时抛（由调用方决定关掉哪个）。 */
    public static void install(CrossServerRouterGateway gateway) {
        Objects.requireNonNull(gateway, "gateway");
        LOCK.lock();
        try {
            if (current != null) {
                throw new IllegalStateException("已有一个多路跨服网关在运行：先 uninstall 再安装");
            }
            current = gateway;
        } finally {
            LOCK.unlock();
        }
    }

    /** 拆除（只拆自己装的那个）。 */
    public static boolean uninstall(CrossServerRouterGateway gateway) {
        LOCK.lock();
        try {
            if (current == null || current != gateway) {
                return false;
            }
            current = null;
            return true;
        } finally {
            LOCK.unlock();
        }
    }

    public static Optional<CrossServerRouterGateway> current() {
        return Optional.ofNullable(current);
    }
}
