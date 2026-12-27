package com.zyd.game.gameserver.module.match;

import java.util.Collections;

import com.zyd.game.engine.api.ServerContext;
import com.zyd.game.engine.api.extension.request.pb.ListenCmdPbRequest;
import com.zyd.game.engine.api.log.EngineLogger;
import com.zyd.game.engine.api.session.Session;
import com.zyd.game.gameserver.crossserver.CrossServerRouterGateway;
import com.zyd.game.gameserver.crossserver.CrossServerRouterRuntime;
import com.zyd.game.gameserver.module.room.RoomRuntime;
import com.zyd.game.gameserver.user.User;
import com.zyd.game.misc.room.core.RoomCommands;
import com.zyd.game.misc.room.core.RoomResultConst;
import com.zyd.game.misc.room.runtime.RoomManager;
import com.zyd.game.protobuf.support.Message;
import com.zyd.game.risk.CommandClass;
import com.zyd.game.risk.CommandType;
import com.zyd.game.rpc.match.MatchCalls;
import com.zyd.game.rpc.match.MatchCancelCodec;
import com.zyd.game.rpc.match.MatchCancelReply;
import com.zyd.game.rpc.match.MatchCancelRequest;
import com.zyd.game.rpc.match.MatchJoinCodec;
import com.zyd.game.rpc.match.MatchJoinReply;
import com.zyd.game.rpc.match.MatchJoinRequest;
import com.zyd.game.rpc.peer.PeerCallReply;
import com.zyd.game.rpc.peer.PeerStatus;

/**
 * <b>匹配命令监听器</b>：{@code 2_5} 快速匹配、{@code 2_6} 取消匹配。
 *
 * <p>匹配是独立特性，不属于房间模块：这里只把意图送到跨服匹配队列（{@code match} purpose），
 * 凑桌结果由跨服在 {@code 2_103} 推送。{@code roomType} 必填且必须是本服已注册的房型
 * （经 {@link RoomManager#findRoomType} 查询），不再有默认游戏回落。
 *
 * <p><b>并发</b>：无可变状态；每个请求在各自的会话 lane 上执行。
 */
@CommandClass(CommandType.GAMEPLAY)
public final class MatchCommandListeners {

    private final ServerContext server;

    public MatchCommandListeners(ServerContext server) {
        this.server = server;
    }

    /** {@code 2_5} 快速匹配。 */
    @ListenCmdPbRequest(RoomCommands.MATCH)
    public void handleMatch(String cmd, Message requestMsg, Session session) {
        User user = requireLogin(cmd, session);
        if (user == null) {
            return;
        }
        RoomManager manager = RoomRuntime.manager().orElse(null);
        if (manager == null) {
            EngineLogger.defaultLog.warn("<MatchCommandListeners> 房间运行时未就绪，cmd={} session={}", cmd, session);
            send(cmd, busyMessage(), session);
            return;
        }
        String roomType = requestMsg.hasValueActually("roomType") ? requestMsg.getString("roomType") : "";
        if (roomType.isBlank() || manager.findRoomType(roomType) == null) {
            EngineLogger.defaultLog.warn("<MatchCommandListeners> 未知的房间类型 userId={} roomType={}",
                    user.getId(), roomType);
            send(cmd, Message.create().putInt("resultConst", RoomResultConst.GAME_REJECTED)
                    .putString("resultMsg", "未知的房间类型"), session);
            return;
        }
        int zoneId = user.getZone().getZoneId();
        int rating = requestMsg.getInt("rating");
        CrossServerRouterGateway gateway = requireGateway(cmd, session, user);
        if (gateway == null) {
            return;
        }
        byte[] payload = new MatchJoinCodec().encodeRequest(new Object[] {new MatchJoinRequest(
                matchRequestId(user, "join"), user.getId(), zoneId, roomType, rating,
                System.currentTimeMillis())});
        PeerCallReply reply = gateway.call(MatchCalls.PURPOSE, zoneId, MatchCalls.OPERATION_JOIN, payload);
        if (reply.status() != PeerStatus.OK) {
            onMatchFailure(cmd, session, user, reply);
            return;
        }
        MatchJoinReply join = (MatchJoinReply) new MatchJoinCodec().decodeReply(reply.payload());
        if (join.accepted()) {
            // 2_104 等待回执：排队位置来自匹配单元（0 = 本刻已凑成一桌，2_103 随后到）。
            MatchFlowRuntime.current().ifPresent(flow -> flow.pushMatchAck(
                    user.getId(), roomType, "QUEUED", Math.max(0, join.position())));
        }
        send(cmd, Message.create()
                .putInt("resultConst", join.accepted() ? 0 : RoomResultConst.INTERNAL)
                .putString("resultMsg", join.reason()), session);
    }

    /** {@code 2_6} 取消匹配（幂等：不在队列里也回成功）。 */
    @ListenCmdPbRequest(RoomCommands.MATCH_CANCEL)
    public void handleMatchCancel(String cmd, Message requestMsg, Session session) {
        User user = requireLogin(cmd, session);
        if (user == null) {
            return;
        }
        int zoneId = user.getZone().getZoneId();
        String roomType = requestMsg.hasValueActually("roomType") ? requestMsg.getString("roomType") : "";
        int ratingBucket = requestMsg.getInt("ratingBucket");
        CrossServerRouterGateway gateway = requireGateway(cmd, session, user);
        if (gateway == null) {
            return;
        }
        byte[] payload = new MatchCancelCodec().encodeRequest(new Object[] {new MatchCancelRequest(
                matchRequestId(user, "cancel"), user.getId(), roomType, ratingBucket)});
        PeerCallReply reply = gateway.call(MatchCalls.PURPOSE, zoneId, MatchCalls.OPERATION_CANCEL, payload);
        if (reply.status() != PeerStatus.OK) {
            onMatchFailure(cmd, session, user, reply);
            return;
        }
        MatchCancelReply cancel = (MatchCancelReply) new MatchCancelCodec().decodeReply(reply.payload());
        if (cancel.cancelled()) {
            MatchFlowRuntime.current().ifPresent(flow -> flow.pushMatchAck(
                    user.getId(), roomType, "CANCELLED", 0));
        }
        send(cmd, Message.create().putInt("resultConst", 0).putString("resultMsg", cancel.reason()), session);
    }

    /** 取跨服网关；未启用时已回包并返回 {@code null}。 */
    private CrossServerRouterGateway requireGateway(String cmd, Session session, User user) {
        CrossServerRouterGateway gateway = CrossServerRouterRuntime.current().orElse(null);
        if (gateway == null) {
            EngineLogger.defaultLog.warn("<MatchCommandListeners> 跨服网关未启用，匹配不可用 cmd={} userId={}",
                    cmd, user.getId());
            send(cmd, busyMessage(), session);
        }
        return gateway;
    }

    private void onMatchFailure(String cmd, Session session, User user, PeerCallReply reply) {
        EngineLogger.defaultLog.warn("<MatchCommandListeners> 匹配调用失败 cmd={} userId={} status={} reason={}",
                cmd, user.getId(), reply.status(), reply.reason());
        send(cmd, Message.create().putInt("resultConst", RoomResultConst.ROOM_BUSY)
                .putString("resultMsg", "匹配服务暂不可用"), session);
    }

    /** 幂等 id：同一用户同一动作在同一毫秒内可重投去重。 */
    private static String matchRequestId(User user, String action) {
        return "match:" + action + ":" + user.getId() + ":" + System.currentTimeMillis();
    }

    private static Message busyMessage() {
        return Message.create()
                .putInt("resultConst", RoomResultConst.ROOM_BUSY)
                .putString("resultMsg", "房间忙，请稍后重试");
    }

    private void send(String cmd, Message response, Session session) {
        server.sendCmdPbResponse(cmd, response, Collections.singletonList(session));
    }

    private static User requireLogin(String cmd, Session session) {
        if (!session.isValidated()) {
            EngineLogger.defaultLog.warn("<MatchCommandListeners> 会话未验证，忽略命令。cmd={} session={}", cmd,
                    session);
            return null;
        }
        User user = session.getPropValue(User.class);
        if (user == null) {
            EngineLogger.defaultLog.warn("<MatchCommandListeners> 会话上没有 User，忽略命令。cmd={} session={}",
                    cmd, session);
        }
        return user;
    }
}
