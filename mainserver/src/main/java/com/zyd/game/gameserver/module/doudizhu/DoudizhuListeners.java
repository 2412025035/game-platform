package com.zyd.game.gameserver.module.doudizhu;

import com.zyd.game.engine.api.ServerContext;
import com.zyd.game.engine.api.extension.request.pb.ListenCmdPbRequest;
import com.zyd.game.engine.api.log.EngineLogger;
import com.zyd.game.engine.api.session.Session;
import com.zyd.game.gameserver.module.room.RoomRuntime;
import com.zyd.game.gameserver.user.User;
import com.zyd.game.misc.room.core.GameCommand;
import com.zyd.game.misc.room.core.RoomResultConst;
import com.zyd.game.misc.room.runtime.RoomManager;
import com.zyd.game.protobuf.support.Message;
import com.zyd.game.protobuf.support.ProtobufMessage;
import com.zyd.game.risk.CommandClass;
import com.zyd.game.risk.CommandType;
import com.zyd.game.rpc.match.CrossResultCodes;

import java.util.Collections;
import java.util.concurrent.CompletionException;

/**
 * <b>斗地主游戏内命令监听器</b>：{@code 3_0} 叫分、{@code 3_1} 出牌、{@code 3_2} 过牌、{@code 3_3} 提示。
 *
 * <h2>执行点</h2>
 * 监听方法跑在<b>会话 lane</b>上，房间状态只能由<b>房间 actor</b> 改。所以每个方法只做
 * 「取用户 → 把命令投给 {@link RoomManager#command} → 回到会话 lane 回执」，
 * 与 {@code RoomCommandListeners} 同构；本类不碰局面。
 *
 * <h2>为什么回执恒为 0，规则错误走 {@code 3_200}</h2>
 * 回执只表示「命令已收到」。规则错误（没轮到你、压不住、自由出牌不能过）由房间线程里的插件
 * 经 {@code 3_200} 推给犯错者，带具体错误码；客户端不必在同一字段上解析两层含义。
 *
 * <p><b>并发</b>：同会话命令在会话 lane 上串行；不同会话并发，房间内部串行化。
 */
@CommandClass(CommandType.GAMEPLAY)
public final class DoudizhuListeners {

    private final ServerContext server;

    /**
     * @param server 引擎上下文（回包要用它）
     */
    public DoudizhuListeners(ServerContext server) {
        this.server = server;
    }

    /**
     * 原始命令消息的 protobuf 字节；消息不支持序列化（测试里的 HashMessage）返回 {@code null}。
     */
    private static byte[] encodeRequest(Message requestMsg) {
        if (requestMsg == null) {
            return null;
        }
        try {
            java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream(requestMsg.getSerializedSize());
            requestMsg.writeTo(buffer);
            return buffer.toByteArray();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static User requireLogin(String cmd, Session session) {
        if (!session.isValidated()) {
            EngineLogger.defaultLog.warn("<DoudizhuListeners> 会话未验证，忽略命令。cmd={} session={}", cmd, session);
            return null;
        }
        User user = session.getPropValue(User.class);
        if (user == null) {
            EngineLogger.defaultLog.warn("<DoudizhuListeners> 会话上没有 User，忽略命令。cmd={} session={}",
                    cmd, session);
        }
        return user;
    }

    /**
     * 响应消息全限定名（描述符池按 package + '.' + message 查）。
     */
    static String responseClass(String message) {
        return DoudizhuListeners.class.getPackageName() + "." + message;
    }

    /**
     * 叫分（{@code 3_0}）。
     */
    @ListenCmdPbRequest(DoudizhuCommands.BID)
    public void handleBid(String cmd, Message requestMsg, Session session) {
        dispatch(cmd, "BidResp", requestMsg, session);
    }

    /**
     * 出牌（{@code 3_1}）。
     */
    @ListenCmdPbRequest(DoudizhuCommands.PLAY)
    public void handlePlay(String cmd, Message requestMsg, Session session) {
        dispatch(cmd, "PlayResp", requestMsg, session);
    }

    /**
     * 过牌（{@code 3_2}）。
     */
    @ListenCmdPbRequest(DoudizhuCommands.PASS)
    public void handlePass(String cmd, Message requestMsg, Session session) {
        dispatch(cmd, "PassResp", requestMsg, session);
    }

    /**
     * 提示（{@code 3_3}）：插件另发 {@code 3_3 HintResp}，这里的回执只是确认收到。
     */
    @ListenCmdPbRequest(DoudizhuCommands.HINT)
    public void handleHint(String cmd, Message requestMsg, Session session) {
        dispatch(cmd, "HintResp", requestMsg, session);
    }

    /**
     * 把游戏命令转发到跨服房间单元（{@code room.command}）。
     *
     * @return {@code true} = 已按跨服结论回包；{@code false} = 跨服网关未启用（调用方回房间不存在）
     */
    private boolean forwardCross(String cmd, String respMessage, Message requestMsg, Session session, User user,
                                 String roomId) {
        com.zyd.game.gameserver.crossserver.CrossServerRouterGateway gateway =
                com.zyd.game.gameserver.crossserver.CrossServerRouterRuntime.current().orElse(null);
        if (gateway == null) {
            return false;
        }
        byte[] body = encodeRequest(requestMsg);
        if (body == null) {
            send(cmd, response(respMessage, RoomResultConst.ROOM_BUSY, "命令无法编码"), session);
            return true;
        }
        int zoneId = user.getZone().getZoneId();
        long leaseEpoch = gateway.route(com.zyd.game.rpc.match.RoomCalls.PURPOSE, zoneId)
                .map(com.zyd.game.gameserver.crossserver.CrossServerRouterGateway.Route::ownerEpoch).orElse(0L);
        byte[] request = new com.zyd.game.rpc.match.RoomCommandCodec().encodeRequest(new Object[]{
                new com.zyd.game.rpc.match.RoomCommandRequest("room:game:" + user.getId() + ":" + cmd + ":"
                        + System.nanoTime(), user.getId(), roomId, cmd, body, leaseEpoch)});
        com.zyd.game.rpc.peer.PeerCallReply reply = gateway.call(com.zyd.game.rpc.match.RoomCalls.PURPOSE,
                zoneId, com.zyd.game.rpc.match.RoomCalls.OPERATION_COMMAND, request);
        if (reply.status() != com.zyd.game.rpc.peer.PeerStatus.OK) {
            EngineLogger.defaultLog.warn("<DoudizhuListeners> 跨服游戏命令调用失败 cmd={} room={} user={} status={}",
                    cmd, roomId, user.getId(), reply.status());
            send(cmd, response(respMessage, RoomResultConst.ROOM_BUSY, "房间忙，请稍后重试"), session);
            return true;
        }
        com.zyd.game.rpc.match.RoomCommandReply decoded;
        try {
            decoded = (com.zyd.game.rpc.match.RoomCommandReply) new com.zyd.game.rpc.match.RoomCommandCodec()
                    .decodeReply(reply.payload());
        } catch (RuntimeException e) {
            send(cmd, response(respMessage, RoomResultConst.ROOM_BUSY, "命令执行失败"), session);
            return true;
        }
        if (decoded.accepted()) {
            send(cmd, response(respMessage, 0, ""), session);
        } else if (CrossResultCodes.ROOM_NOT_FOUND.equals(decoded.resultCode())) {
            send(cmd, response(respMessage, RoomResultConst.ROOM_NOT_FOUND, "房间不存在"), session);
        } else {
            send(cmd, response(respMessage, RoomResultConst.ROOM_BUSY, decoded.resultCode()), session);
        }
        return true;
    }

    private void dispatch(String cmd, String respMessage, Message requestMsg, Session session) {
        User user = requireLogin(cmd, session);
        if (user == null) {
            return;
        }
        RoomManager manager = RoomRuntime.manager().orElse(null);
        if (manager == null) {
            EngineLogger.defaultLog.warn("<DoudizhuListeners> 房间运行时未就绪，cmd={} session={}", cmd, session);
            send(cmd, response(respMessage, RoomResultConst.ROOM_BUSY, "房间忙，请稍后重试"), session);
            return;
        }
        String roomId = requestMsg.getString("roomId");
        if (manager.room(roomId) == null) {
            // 本地没有这张桌：它可能在跨服 ddz-room（匹配凑桌后建房）。转发原始命令字节。
            if (forwardCross(cmd, respMessage, requestMsg, session, user, roomId)) {
                return;
            }
            send(cmd, response(respMessage, RoomResultConst.ROOM_NOT_FOUND, "房间不存在"), session);
            return;
        }
        try {
            manager.command(roomId, user.getId(), new GameCommand(user.getId(), cmd, requestMsg))
                    .whenComplete((ignored, error) -> onSession(cmd, session, () -> {
                        if (error != null) {
                            Throwable cause = error instanceof CompletionException && error.getCause() != null
                                    ? error.getCause() : error;
                            EngineLogger.defaultLog.warn(
                                    "<DoudizhuListeners> 游戏命令失败 cmd={} room={} user={}",
                                    cmd, roomId, user.getId(), cause);
                            send(cmd, response(respMessage, RoomResultConst.ROOM_BUSY, "命令执行失败"), session);
                            return;
                        }
                        send(cmd, response(respMessage, 0, ""), session);
                    }));
        } catch (IllegalStateException e) {
            send(cmd, response(respMessage, RoomResultConst.ROOM_BUSY, "房间忙，请稍后重试"), session);
        }
    }

    /**
     * 回到会话 lane 再回包（与 {@code RoomCommandListeners#onSession} 同一理由：
     * 下行队列属于会话，不该在房间线程上直接写）。
     */
    private void onSession(String cmd, Session session, Runnable task) {
        try {
            server.sessionRequestExecutor().submit(session.getSessionIdKey(), task);
        } catch (RuntimeException e) {
            EngineLogger.defaultLog.warn("<DoudizhuListeners> 会话已不可用，跳过回包 cmd={} session={}",
                    cmd, session);
        }
    }

    private Message response(String respMessage, int resultConst, String resultMsg) {
        return ProtobufMessage.create(responseClass(respMessage))
                .putInt("resultConst", resultConst)
                .putString("resultMsg", resultMsg);
    }

    private void send(String cmd, Message response, Session session) {
        server.sendCmdPbResponse(cmd, response, Collections.singletonList(session));
    }
}
