package com.zyd.game.gameserver.module.room;

import java.util.Optional;

import com.zyd.game.gameserver.module.room.runtime.RoomManager;

/**
 * <b>房间运行时的进程级持有者</b>：启动期由 {@link RoomExtension} 装，关闭期拆。
 *
 * <h2>为什么是持有者而不是把管理器塞进监听器</h2>
 * 监听器在 {@code init()} 里注册，而房间运行时依赖 scheduler / actor 入口都已就绪；
 * 「监听器总是注册、运行时可能未装」的形态让未就绪时能回一个可解释的错误码
 * （{@code ROOM_BUSY}），而不是让命令映射看起来缺失。
 *
 * <h2>为什么房间类型由各游戏模块自己注册</h2>
 * 房间核心是通用的：它不知道斗地主有几张牌、几人一桌。类型（{@code RoomType}）与规则
 * （{@code GameHandler}）属于具体游戏，由该游戏的扩展在启动时调用
 * {@link RoomManager#registerRoomType} / {@link RoomManager#registerGameHandler}。
 * 本类因此不内置任何游戏。
 *
 * <p><b>并发</b>：{@code volatile} 字段；安装/拆除在生命周期线程各一次，读路径无锁。
 */
public final class RoomRuntime {

    private static volatile RoomManager manager;

    private RoomRuntime() {
    }

    /**
     * 安装（启动链调用一次）。
     *
     * @param roomManager 已装配的房间管理器
     * @throws IllegalArgumentException 为 null
     * @throws IllegalStateException    已经装过
     */
    public static void install(RoomManager roomManager) {
        if (roomManager == null) {
            throw new IllegalArgumentException("roomManager 不能为 null");
        }
        if (manager != null) {
            throw new IllegalStateException("<RoomRuntime> 已经安装过：重复安装说明有人绕过了 RoomExtension 的生命周期");
        }
        manager = roomManager;
    }

    /** @return 管理器；未安装 / 已拆除时为空 */
    public static Optional<RoomManager> manager() {
        return Optional.ofNullable(manager);
    }

    /** 拆除（幂等）：先解散房间再摘引用。 */
    public static void uninstall() {
        RoomManager current = manager;
        manager = null;
        if (current != null) {
            current.close();
        }
    }
}
