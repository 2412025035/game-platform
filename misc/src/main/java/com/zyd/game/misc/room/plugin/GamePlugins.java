package com.zyd.game.misc.room.plugin;

import java.util.ArrayList;
import java.util.List;
import java.util.ServiceLoader;

import com.zyd.game.misc.room.core.GameHandler;
import com.zyd.game.misc.room.core.RoomType;
import com.zyd.game.misc.room.runtime.RoomManager;

/**
 * <b>游戏插件装配工具</b>：发现 {@code META-INF/services} 里的 {@link GamePlugin} 并注册进
 * {@link RoomManager}。
 *
 * <p>组合根只需调用 {@link #registerAll(RoomManager)}；测试可以直接传入固定插件列表。
 * 不引入反射扫描、不强加依赖注入容器。
 */
public final class GamePlugins {

    private GamePlugins() {
    }

    /**
     * 从 {@code ServiceLoader} 发现全部已安装插件。
     *
     * @return 不可变插件列表（按 classpath 顺序）
     */
    public static List<GamePlugin> load() {
        List<GamePlugin> plugins = new ArrayList<>();
        for (GamePlugin plugin : ServiceLoader.load(GamePlugin.class)) {
            plugins.add(plugin);
        }
        return List.copyOf(plugins);
    }

    /**
     * 把插件列表里的房型与处理器注册进管理器。
     *
     * @param manager 房间管理器
     * @param plugins 插件列表
     */
    public static void register(RoomManager manager, Iterable<GamePlugin> plugins) {
        for (GamePlugin plugin : plugins) {
            for (RoomType type : plugin.roomTypes()) {
                manager.registerRoomType(type);
            }
            for (GameHandler handler : plugin.gameHandlers()) {
                manager.registerGameHandler(handler);
            }
        }
    }

    /**
     * 发现并注册全部已安装插件。
     *
     * @param manager 房间管理器
     */
    public static void registerAll(RoomManager manager) {
        register(manager, load());
    }
}
