package com.zyd.game.gameserver.module.match;

import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 进程级的 {@link MatchFlowService} 持有者（与 {@code RoomRuntime} 同款）。
 *
 * <p><b>为什么用静态持有者</b>：入站 {@code match.found} 处理器与 {@code 2_5}/{@code 2_6} 监听器
 * 拿不到扩展实例；由 {@code MatchExtension} 在启动时安装，其它代码只读。
 */
public final class MatchFlowRuntime {

    private static volatile MatchFlowService current;

    private static final ReentrantLock LOCK = new ReentrantLock();

    private MatchFlowRuntime() {
    }

    public static void install(MatchFlowService service) {
        Objects.requireNonNull(service, "service");
        LOCK.lock();
        try {
            current = service;
        } finally {
            LOCK.unlock();
        }
    }

    public static boolean uninstall(MatchFlowService service) {
        LOCK.lock();
        try {
            if (current != service) {
                return false;
            }
            current = null;
            return true;
        } finally {
            LOCK.unlock();
        }
    }

    public static Optional<MatchFlowService> current() {
        return Optional.ofNullable(current);
    }
}
