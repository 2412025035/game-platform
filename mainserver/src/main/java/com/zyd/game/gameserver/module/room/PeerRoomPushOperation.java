package com.zyd.game.gameserver.module.room;

import com.zyd.game.gameserver.peer.PeerOperations;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;

import com.zyd.game.gameserver.compat.PbResponseSender;
import com.zyd.game.misc.room.core.RoomCommands;
import com.zyd.game.misc.room.plugin.GamePlugin;
import com.zyd.game.protobuf.support.Message;
import com.zyd.game.protobuf.support.ProtobufMessage;
import com.zyd.game.rpc.peer.PeerCall;
import com.zyd.game.rpc.peer.PeerCallHandler;
import com.zyd.game.rpc.peer.PeerResult;
import com.zyd.game.gameserver.user.User;
import com.zyd.game.gameserver.user.UserService;
import com.zyd.game.protobuf.support.ProtobufMappingPool;
import java.util.LinkedHashMap;

/**
 * <b>跨服房间的下行入站操作</b>：跨服房间经通道 C 推来的投影，在这里转成会话推送。
 *
 * <h2>为什么入站只用几个粗粒度操作</h2>
 * 通道 C 的 payload 是「跨服房间已经按协议描述符编码好的下行消息字节」。游戏服不需要认识
 * 房间的业务状态，只需要知道「按哪个 cmd 发给谁」：
 * <ul>
 *   <li>{@code 2_100 / 2_101 / 2_102 / 2_200}：从调用上下文取 {@code crossserver.userId}；</li>
 *   <li>{@code room.game:<cmd>}：插件自己的 {@code 3_*} 命令，cmd 在事件名后缀里。</li>
 * </ul>
 *
 * <h2>为什么参数校验失败也要回 OK</h2>
 * 通道 C 是可丢通知：对端不发重试、也不等结论。回 {@code REJECTED} 只会让跨服日志里多一条
 * 「推送被拒」，而真正该做的是丢弃这条推送（重连会重放全量状态）。
 *
 * <h2>为什么目标玩家不在线直接丢</h2>
 * 与离线邮件不同，推送没有补偿语义：会话已断时重放状态才是正确路径，而不是缓存一条旧推送。
 *
 * <p><b>并发</b>：处理器会被不同 lane 并发调用；实现只依赖线程安全的 {@link PbResponseSender}。
 */
public final class PeerRoomPushOperation {

    /** 进站操作名前缀：{@code room.game:} 后面跟插件 cmd。 */
    public static final String GAME_PREFIX = "room.game:";

    /** 调用上下文里的用户键（由跨服网关填写）。 */
    public static final String CONTEXT_USER_ID = "crossserver.userId";

    private PeerRoomPushOperation() {
    }

    /**
     * 登记入站操作。<b>必须在 {@code PeerService} 启动之前调</b>。
     *
     * @param sender  回包出口（按调用时解析：组合根可能晚于本登记安装）
     * @param plugins 已装配的玩法插件：按其 {@link GamePlugin#pushCommands()} 登记
     *                {@code room.game:<cmd>} 入站操作
     */
    public static void register(Supplier<PbResponseSender> sender, Iterable<GamePlugin> plugins) {
        Objects.requireNonNull(sender, "sender");
        for (Map.Entry<String, PeerCallHandler> entry : bind(sender, plugins).entrySet()) {
            PeerOperations.register(entry.getKey(), entry.getValue());
        }
    }

    /** 绑定出处理器表（包内可见：用例要能测而不碰进程级登记表）。 */
    static Map<String, PeerCallHandler> bind(Supplier<PbResponseSender> sender, Iterable<GamePlugin> plugins) {
        Map<String, PeerCallHandler> handlers = new LinkedHashMap<>();
        for (String cmd : new String[] {RoomCommands.STATE, RoomCommands.SETTLEMENT,
                RoomCommands.DISMISSED, RoomCommands.ERROR}) {
            handlers.put(cmd, call -> push(call, cmd, sender.get()));
        }
        for (GamePlugin plugin : plugins) {
            for (String cmd : plugin.pushCommands()) {
                String operation = GAME_PREFIX + cmd;
                PeerCallHandler previous = handlers.putIfAbsent(operation, call -> push(call, cmd, sender.get()));
                if (previous != null) {
                    throw new IllegalStateException("两个插件声明了同一个推送命令字：「" + cmd
                            + "」（入站操作 " + operation + " 会有一个被覆盖）");
                }
            }
        }
        return Map.copyOf(handlers);
    }

    /**
     * 处理一次下行推送。
     *
     * @param call   调用（上下文里有目标用户，载荷是该 cmd 的下行消息字节）
     * @param cmd    下行命令字
     * @param sender 回包出口
     * @return 恒为 OK（可丢通知，见类注释）
     */
    static PeerResult push(PeerCall call, String cmd, PbResponseSender sender) {
        long userId = userIdOf(call);
        if (userId <= 0) {
            return PeerResult.of(new byte[0]);
        }
        // 离线直接丢：推送没有补偿语义，重连时由进房重放全量状态。
        User target = UserService.instance.getOnlineUserByUserId(userId);
        if (target == null) {
            return PeerResult.of(new byte[0]);
        }
        Optional<Message> message = decode(cmd, call.payload());
        message.ifPresent(msg -> sender.send(cmd, msg, target));
        return PeerResult.of(new byte[0]);
    }

    /** 从上下文取目标用户；缺失或非法返回 {@code 0}。 */
    public static long userIdOf(PeerCall call) {
        String raw = call.context() == null ? null : call.context().get(CONTEXT_USER_ID);
        if (raw == null || raw.isBlank()) {
            return 0L;
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    /**
     * 按 cmd 从描述符池解析下行消息。
     *
     * <p>解析失败返回空：跨服与本服的协议版本可能短暂不一致，丢掉一条推送比让入站调用失败更好。
     */
    static Optional<Message> decode(String cmd, byte[] payload) {
        if (payload == null || payload.length == 0) {
            return Optional.empty();
        }
        String msgClsName = ProtobufMappingPool.instance
                .getMsgClsName(ProtobufMappingPool.ProtobufMappingType.RESPONSE, cmd);
        if (msgClsName == null) {
            return Optional.empty();
        }
        try {
            return Optional.of(ProtobufMessage.create(msgClsName, payload));
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }
}
