package com.zyd.game.misc.room.plugin;

import java.util.List;

import com.zyd.game.misc.room.core.GameHandler;
import com.zyd.game.misc.room.core.RoomType;

/**
 * <b>游戏插件 SPI</b>：一个游戏模块向通用房间框架描述「提供哪些房型与规则处理器」。
 *
 * <p>插件只依赖 {@code misc.room.core} 的纯逻辑接口，不依赖 actor / 引擎 / 协议；
 * 由运行时的组合根（游戏服或跨服的房间装配点）通过 {@code ServiceLoader} 发现并注册进
 * {@code RoomManager}。通用房间层、跨服房间单元与匹配模块不 import 任何具体游戏类型。
 */
public interface GamePlugin {

    /**
     * 本插件提供的房型（含座位数、超时等配置）。
     *
     * @return 房型列表；不得为 {@code null}
     */
    List<RoomType> roomTypes();

    /**
     * 本插件提供的规则处理器（与 {@link #roomTypes()} 的 {@code gameType} 对应）。
     *
     * @return 处理器列表；不得为 {@code null}
     */
    List<GameHandler> gameHandlers();

    /**
     * 本插件经 {@code RoomLinks#send} 主动推给客户端的命令字（如 {@code 3_100} 发牌通知）。
     *
     * <p>跨服房间经通道 C 回源游戏服时，插件推送的入站操作名是 {@code room.game:<cmd>}。
     * 游戏服（{@code PeerRoomPushOperation}）在启动期按本方法声明的命令字登记入站操作 ——
     * 漏声明会让那条推送被互调层当成「未注册操作」丢掉，而日志里只有一条 UNSUPPORTED。
     *
     * @return 命令字列表；不得为 {@code null}（没有主动推送的插件返回空列表）
     */
    List<String> pushCommands();
}
