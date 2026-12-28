package com.zyd.game.gameserver.module.room;

import java.util.Collections;
import java.util.concurrent.CompletionException;

import com.zyd.game.engine.api.ServerContext;
import com.zyd.game.engine.api.log.EngineLogger;
import com.zyd.game.engine.api.session.Session;
import com.zyd.game.gameserver.crossserver.CrossServerRouterGateway;
import com.zyd.game.gameserver.crossserver.CrossServerRouterRuntime;
import com.zyd.game.gameserver.user.User;
import com.zyd.game.misc.room.core.GameCommand;
import com.zyd.game.misc.room.core.RoomResultConst;
import com.zyd.game.misc.room.runtime.RoomManager;
import com.zyd.game.protobuf.support.Message;
import com.zyd.game.protobuf.support.MessageBytes;
import com.zyd.game.protobuf.support.ProtobufMessage;
import com.zyd.game.rpc.match.CrossResultCodes;
import com.zyd.game.rpc.match.RoomCalls;
import com.zyd.game.rpc.match.RoomCommandReply;
import com.zyd.game.rpc.match.RoomGameCommandCodec;
import com.zyd.game.rpc.match.RoomGameCommandRequest;

/**
 * 通用游戏命令入口：会话校验、本地/跨服路由、不透明负载编码、回包与异常映射。
 * 通用层不识别具体游戏的命令字和负载。
 */
public final class RoomGameCommandService {

    private final ServerContext server;
    private final String caller;
    private final RoomCrossClient crossClient = new RoomCrossClient();

    public RoomGameCommandService(ServerContext server, String caller) {
        this.server = server;
        this.caller = caller;
    }

    public void execute(String gameCmd, String responseClass, Message requestMsg, Session session) {
        User user = requireLogin(gameCmd, session);
        if (user == null) {
            return;
        }
        RoomManager manager = RoomRuntime.manager().orElse(null);
        if (manager == null) {
            EngineLogger.defaultLog.warn("<{}> 房间运行时未就绪，cmd={} session={}", caller, gameCmd, session);
            send(session, gameCmd, response(responseClass, RoomResultConst.ROOM_BUSY, "房间忙，请稍后重试"));
            return;
        }
        String roomId = requestMsg.getString("roomId");
        if (manager.room(roomId) == null) {
            forwardCross(gameCmd, responseClass, requestMsg, session, user, roomId);
            return;
        }
        try {
            byte[] payload = MessageBytes.tryEncode(requestMsg).orElseGet(() -> new byte[0]);
            manager.command(roomId, user.getId(), new GameCommand(user.getId(), gameCmd, payload))
                    .whenComplete((ignored, error) -> onSession(session, gameCmd, () -> {
                        if (error != null) {
                            Throwable cause = error instanceof CompletionException && error.getCause() != null
                                    ? error.getCause() : error;
                            EngineLogger.defaultLog.warn("<{}> 游戏命令失败 cmd={} room={} user={}",
                                    caller, gameCmd, roomId, user.getId(), cause);
                            send(session, gameCmd, response(responseClass, RoomResultConst.ROOM_BUSY, "命令执行失败"));
                            return;
                        }
                        send(session, gameCmd, response(responseClass, 0, ""));
                    }));
        } catch (IllegalStateException e) {
            send(session, gameCmd, response(responseClass, RoomResultConst.ROOM_BUSY, "房间忙，请稍后重试"));
        }
    }

    private void forwardCross(String gameCmd, String responseClass, Message requestMsg, Session session,
                              User user, String roomId) {
        CrossServerRouterGateway gateway = CrossServerRouterRuntime.current().orElse(null);
        if (gateway == null) {
            send(session, gameCmd, response(responseClass, RoomResultConst.ROOM_NOT_FOUND, "房间不存在"));
            return;
        }
        byte[] body = MessageBytes.tryEncode(requestMsg).orElse(null);
        if (body == null) {
            send(session, gameCmd, response(responseClass, RoomResultConst.ROOM_BUSY, "命令无法编码"));
            return;
        }
        int zoneId = user.getZone().getZoneId();
        RoomGameCommandRequest request = new RoomGameCommandRequest(
                "room:game:" + user.getId() + ":" + gameCmd + ":" + System.nanoTime(),
                user.getId(), roomId, gameCmd, body, crossClient.leaseEpoch(gateway, zoneId));
        RoomCommandReply reply = crossClient.call(caller, gateway, zoneId,
                RoomCalls.OPERATION_GAME_COMMAND, new RoomGameCommandCodec(), request);
        if (reply.accepted()) {
            send(session, gameCmd, response(responseClass, 0, ""));
        } else if (CrossResultCodes.ROOM_NOT_FOUND.equals(reply.resultCode())) {
            send(session, gameCmd, response(responseClass, RoomResultConst.ROOM_NOT_FOUND, "房间不存在"));
        } else {
            send(session, gameCmd, response(responseClass, RoomResultConst.ROOM_BUSY, reply.resultCode()));
        }
    }

    private User requireLogin(String gameCmd, Session session) {
        if (!session.isValidated()) {
            EngineLogger.defaultLog.warn("<{}> 会话未验证，忽略命令。cmd={} session={}", caller, gameCmd, session);
            return null;
        }
        User user = session.getPropValue(User.class);
        if (user == null) {
            EngineLogger.defaultLog.warn("<{}> 会话上没有 User，忽略命令。cmd={} session={}",
                    caller, gameCmd, session);
        }
        return user;
    }

    private void onSession(Session session, String gameCmd, Runnable task) {
        try {
            server.sessionRequestExecutor().submit(session.getSessionIdKey(), task);
        } catch (RuntimeException e) {
            EngineLogger.defaultLog.warn("<{}> 会话已不可用，跳过回包 cmd={} session={}",
                    caller, gameCmd, session);
        }
    }

    private static Message response(String responseClass, int resultConst, String resultMsg) {
        return ProtobufMessage.create(responseClass)
                .putInt("resultConst", resultConst)
                .putString("resultMsg", resultMsg);
    }

    private void send(Session session, String gameCmd, Message response) {
        server.sendCmdPbResponse(gameCmd, response, Collections.singletonList(session));
    }
}
