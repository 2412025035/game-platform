package com.zyd.game.gameserver.module.room;

import java.util.Collections;

import com.zyd.game.engine.api.ServerContext;
import com.zyd.game.engine.api.extension.request.pb.ListenCmdPbRequest;
import com.zyd.game.engine.api.log.EngineLogger;
import com.zyd.game.engine.api.session.Session;
import com.zyd.game.gameserver.crossserver.CrossServerRouterGateway;
import com.zyd.game.gameserver.crossserver.CrossServerRouterGateway.Route;
import com.zyd.game.gameserver.crossserver.CrossServerRouterRuntime;
import com.zyd.game.gameserver.module.match.MatchFlowRuntime;
import com.zyd.game.gameserver.module.match.MatchFlowService;
import com.zyd.game.gameserver.user.User;
import com.zyd.game.misc.room.core.JoinResult;
import com.zyd.game.misc.room.core.RoomCommands;
import com.zyd.game.misc.room.core.RoomResultConst;
import com.zyd.game.misc.room.runtime.RoomManager;
import com.zyd.game.protobuf.support.Message;
import com.zyd.game.risk.CommandClass;
import com.zyd.game.risk.CommandType;
import com.zyd.game.rpc.match.CrossResultCodes;
import com.zyd.game.rpc.match.RoomCalls;
import com.zyd.game.rpc.match.RoomCommandReply;
import com.zyd.game.rpc.match.RoomEnterCodec;
import com.zyd.game.rpc.match.RoomEnterReply;
import com.zyd.game.rpc.match.RoomEnterRequest;
import com.zyd.game.rpc.match.RoomLeaveCodec;
import com.zyd.game.rpc.match.RoomLeaveRequest;
import com.zyd.game.rpc.match.RoomNextRoundCodec;
import com.zyd.game.rpc.match.RoomNextRoundRequest;
import com.zyd.game.rpc.match.RoomReadyCodec;
import com.zyd.game.rpc.match.RoomReadyRequest;
import com.zyd.game.rpc.peer.PeerCallReply;
import com.zyd.game.rpc.peer.PeerStatus;
import com.zyd.game.rpc.peer.contract.PeerMethodCodec;

/**
 * <b>通用房间的五条命令</b>（{@code 2_0}–{@code 2_4}，定义见
 * {@code proto/com/zyd/game/gameserver/module/room/room.proto}）。
 *
 * <h2>执行点</h2>
 * 监听方法跑在<b>会话 lane</b>上（同会话 FIFO），而房间状态只能由<b>房间 actor</b> 修改。
 * 所以每个方法都只做「取用户 → 把操作投给 {@link RoomManager}」，结果再回到会话 lane 上回包。
 * 两处串行点由 {@code RoomManager} 的 executor 连接，本类不自己加锁。
 *
 * <h2>为什么房间运行时缺失或忙都回 {@code ROOM_BUSY}</h2>
 * 对客户端而言两者都是「现在做不了，稍后重试」，且都是部署/负载状态，
 * 不该暴露成「cmd 不存在」或「房间不存在」这种误导性的错误。
 *
 * <p><b>并发</b>：无可变状态；每个请求在各自的会话 lane 上执行。
 */
@CommandClass(CommandType.GAMEPLAY)
public final class RoomCommandListeners {

    private static final String CALLER = "RoomCommandListeners";

    private final ServerContext server;
    private final RoomCrossClient crossClient = new RoomCrossClient();

    public RoomCommandListeners(ServerContext server) {
        this.server = server;
    }

    /** {@code 2_0} 建房：房主自动占 0 号座。 */
    @ListenCmdPbRequest(RoomCommands.CREATE)
    public void handleCreate(String cmd, Message requestMsg, Session session) {
        User user = requireLogin(cmd, session);
        if (user == null) {
            return;
        }
        RoomManager manager = requireManager(cmd, session);
        if (manager == null) {
            return;
        }
        String roomType = requestMsg.hasValueActually("roomType") ? requestMsg.getString("roomType") : "";
        try {
            String roomId = manager.createRoom(user.getId(), roomType);
            Message response = Message.create()
                    .putInt("resultConst", 0)
                    .putString("resultMsg", "")
                    .putString("roomId", roomId)
                    .putInt("seat", 0);
            send(cmd, response, session);
        } catch (IllegalArgumentException e) {
            // 未注册的房间类型：客户端传错了，按「游戏拒绝」回，不泄漏服务端配置细节。
            EngineLogger.defaultLog.warn("<RoomCommandListeners> 建房被拒 userId={} roomType={} reason={}",
                    user.getId(), roomType, e.getMessage());
            send(cmd, Message.create().putInt("resultConst", RoomResultConst.GAME_REJECTED)
                    .putString("resultMsg", "未知的房间类型"), session);
        } catch (IllegalStateException e) {
            EngineLogger.defaultLog.warn("<RoomCommandListeners> 建房失败（房间忙） userId={} reason={}",
                    user.getId(), e.getMessage());
            send(cmd, Message.create().putInt("resultConst", RoomResultConst.ROOM_BUSY)
                    .putString("resultMsg", "房间忙，请稍后重试"), session);
        }
    }

    /** {@code 2_1} 加入 / 重连：幂等，成功后的全量状态由 {@code 2_100} 下发。 */
    @ListenCmdPbRequest(RoomCommands.JOIN)
    public void handleJoin(String cmd, Message requestMsg, Session session) {
        User user = requireLogin(cmd, session);
        if (user == null) {
            return;
        }
        RoomManager manager = requireManager(cmd, session);
        if (manager == null) {
            return;
        }
        String roomId = requestMsg.getString("roomId");
        if (manager.room(roomId) == null) {
            // 本地没有这张桌子：它可能在跨服分片里（匹配凑桌后由跨服建房）。
            if (enterCrossRoom(cmd, session, user, roomId)) {
                return;
            }
        }
        try {
            manager.join(roomId, user.getId()).whenComplete((result, error) ->
                    onSession(cmd, session, () -> {
                        if (error != null) {
                            send(cmd, busyMessage(), session);
                            return;
                        }
                        int resultConst = RoomManager.resultConstOf(result);
                        send(cmd, Message.create().putInt("resultConst", resultConst)
                                .putString("resultMsg", result == JoinResult.ROOM_FULL ? "房间已满"
                                        : result == JoinResult.GAME_IN_PROGRESS ? "对局进行中" : ""), session);
                    }));
        } catch (IllegalStateException e) {
            send(cmd, busyMessage(), session);
        }
    }

    /** {@code 2_2} 离开。 */
    @ListenCmdPbRequest(RoomCommands.LEAVE)
    public void handleLeave(String cmd, Message requestMsg, Session session) {
        User user = requireLogin(cmd, session);
        if (user == null) {
            return;
        }
        RoomManager manager = requireManager(cmd, session);
        if (manager == null) {
            return;
        }
        String roomId = requestMsg.getString("roomId");
        if (manager.room(roomId) == null) {
            RoomCommandReply cross = forwardCross(cmd, session, user, RoomCalls.OPERATION_LEAVE,
                    new RoomLeaveCodec(), new RoomLeaveRequest(requestId(user, "leave"), roomId, user.getId(),
                            crossClient.leaseEpoch(gatewayOf(), user.getZone().getZoneId())));
            if (cross != null) {
                int resultConst = cross.accepted() ? 0
                        : (CrossResultCodes.NOT_IN_ROOM.equals(cross.resultCode()) ? RoomResultConst.NOT_IN_ROOM
                        : (CrossResultCodes.ROOM_BUSY.equals(cross.resultCode())
                        || CrossResultCodes.NOT_OWNER.equals(cross.resultCode())
                        ? RoomResultConst.ROOM_BUSY : RoomResultConst.INTERNAL));
                send(cmd, Message.create().putInt("resultConst", resultConst)
                        .putString("resultMsg", cross.accepted() ? "" : cross.resultCode()), session);
                if (cross.accepted()) {
                    MatchFlowRuntime.current().ifPresent(flow -> flow.clearBinding(user.getId()));
                }
                return;
            }
        }
        try {
            manager.leave(roomId, user.getId()).whenComplete((accepted, error) ->
                    onSession(cmd, session, () -> send(cmd, Message.create()
                            .putInt("resultConst", Boolean.TRUE.equals(accepted) ? 0 : RoomResultConst.NOT_IN_ROOM)
                            .putString("resultMsg", ""), session)));
        } catch (IllegalStateException e) {
            send(cmd, busyMessage(), session);
        }
    }

    /** {@code 2_3} 准备 / 取消准备。 */
    @ListenCmdPbRequest(RoomCommands.READY)
    public void handleReady(String cmd, Message requestMsg, Session session) {
        User user = requireLogin(cmd, session);
        if (user == null) {
            return;
        }
        RoomManager manager = requireManager(cmd, session);
        if (manager == null) {
            return;
        }
        String roomId = requestMsg.getString("roomId");
        if (manager.room(roomId) == null) {
            RoomCommandReply cross = forwardCross(cmd, session, user, RoomCalls.OPERATION_READY,
                    new RoomReadyCodec(), new RoomReadyRequest(requestId(user, "ready"), roomId, user.getId(),
                            crossClient.leaseEpoch(gatewayOf(), user.getZone().getZoneId())));
            if (cross != null) {
                int resultConst = cross.accepted() ? 0
                        : (CrossResultCodes.ILLEGAL_PHASE.equals(cross.resultCode()) ? RoomResultConst.ILLEGAL_PHASE
                        : (CrossResultCodes.ROOM_BUSY.equals(cross.resultCode())
                        || CrossResultCodes.NOT_OWNER.equals(cross.resultCode())
                        ? RoomResultConst.ROOM_BUSY : RoomResultConst.ROOM_NOT_FOUND));
                send(cmd, Message.create().putInt("resultConst", resultConst)
                        .putString("resultMsg", cross.accepted() ? "" : cross.resultCode()), session);
                return;
            }
        }
        try {
            manager.ready(roomId, user.getId()).whenComplete((accepted, error) ->
                    onSession(cmd, session, () -> send(cmd, Message.create()
                            .putInt("resultConst", Boolean.TRUE.equals(accepted) ? 0 : RoomResultConst.ILLEGAL_PHASE)
                            .putString("resultMsg", ""), session)));
        } catch (IllegalStateException e) {
            send(cmd, busyMessage(), session);
        }
    }

    /** {@code 2_4} 再来一局投票（无专门回包以外的副作用）。 */
    @ListenCmdPbRequest(RoomCommands.NEXT_ROUND)
    public void handleNextRound(String cmd, Message requestMsg, Session session) {
        User user = requireLogin(cmd, session);
        if (user == null) {
            return;
        }
        RoomManager manager = requireManager(cmd, session);
        if (manager == null) {
            return;
        }
        String roomId = requestMsg.getString("roomId");
        if (manager.room(roomId) == null) {
            RoomCommandReply cross = forwardCross(cmd, session, user, RoomCalls.OPERATION_NEXT_ROUND,
                    new RoomNextRoundCodec(),
                    new RoomNextRoundRequest(requestId(user, "nextRound"), roomId, user.getId(),
                            crossClient.leaseEpoch(gatewayOf(), user.getZone().getZoneId())));
            if (cross != null) {
                int resultConst = cross.accepted() ? 0
                        : (CrossResultCodes.ROOM_BUSY.equals(cross.resultCode())
                        || CrossResultCodes.NOT_OWNER.equals(cross.resultCode())
                        ? RoomResultConst.ROOM_BUSY : RoomResultConst.ROOM_NOT_FOUND);
                send(cmd, Message.create().putInt("resultConst", resultConst), session);
                return;
            }
        }
        try {
            manager.voteNextRound(roomId, user.getId());
            send(cmd, Message.create().putInt("resultConst", 0), session);
        } catch (IllegalStateException e) {
            send(cmd, busyMessage(), session);
        }
    }

    /**
     * 本地没有该房时调用跨服房间的语义化操作（{@code room.leave} / {@code room.ready} / {@code room.nextRound}）。
     *
     * @return {@code null} = 跨服网关未启用（调用方退回本地逻辑）；否则给出跨服受理结论
     */
    private RoomCommandReply forwardCross(String cmd, Session session, User user, String operation,
                                          PeerMethodCodec codec, Object request) {
        CrossServerRouterGateway gateway = gatewayOf();
        if (gateway == null) {
            return null;
        }
        return crossClient.call(CALLER, gateway, user.getZone().getZoneId(), operation, codec, request);
    }

    private static CrossServerRouterGateway gatewayOf() {
        return CrossServerRouterRuntime.current().orElse(null);
    }

    /** 跨服请求的幂等 id。 */
    private static String requestId(User user, String action) {
        return "room:" + action + ":" + user.getId() + ":" + System.nanoTime();
    }

    private void onCrossFailure(String cmd, Session session, User user, PeerCallReply reply) {
        EngineLogger.defaultLog.warn("<RoomCommandListeners> 跨服调用失败 cmd={} userId={} status={} reason={}",
                cmd, user.getId(), reply.status(), reply.reason());
        send(cmd, Message.create().putInt("resultConst", RoomResultConst.ROOM_BUSY)
                .putString("resultMsg", "跨服服务暂不可用"), session);
    }

    /**
     * 本地没有这张桌子时，尝试进跨服房间。
     *
     * @return {@code true} = 已把请求交给跨服（并已回包）；{@code false} = 本地处理（跨服未启用）
     */
    private boolean enterCrossRoom(String cmd, Session session, User user, String roomId) {
        CrossServerRouterGateway gateway = CrossServerRouterRuntime.current().orElse(null);
        if (gateway == null) {
            return false;
        }
        // 房型由跨服房间自身持有（进房请求不再携带 roomType）；绑定只用来确认「这桌确实是该玩家匹配到的」。
        MatchFlowService.Binding binding = MatchFlowRuntime.current()
                .flatMap(flow -> flow.bindingOf(user.getId())).orElse(null);
        if (binding == null || !roomId.equals(binding.roomId())) {
            EngineLogger.defaultLog.warn("<RoomCommandListeners> 跨服进房缺少匹配绑定 userId={} roomId={}",
                    user.getId(), roomId);
            send(cmd, Message.create().putInt("resultConst", RoomResultConst.ROOM_NOT_FOUND)
                    .putString("resultMsg", "房间不存在"), session);
            return true;
        }
        int zoneId = user.getZone().getZoneId();
        long leaseEpoch = gateway.route(RoomCalls.PURPOSE, zoneId)
                .map(Route::ownerEpoch).orElse(0L);
        byte[] payload = new RoomEnterCodec().encodeRequest(new Object[] {new RoomEnterRequest(
                "room:enter:" + user.getId() + ":" + roomId, user.getId(), zoneId, roomId, leaseEpoch)});
        PeerCallReply reply = gateway.call(RoomCalls.PURPOSE, zoneId, RoomCalls.OPERATION_ENTER, payload);
        if (reply.status() != PeerStatus.OK) {
            onCrossFailure(cmd, session, user, reply);
            return true;
        }
        RoomEnterReply enter = (RoomEnterReply) new RoomEnterCodec().decodeReply(reply.payload());
        if (!enter.joined() && CrossResultCodes.NOT_OWNER.equals(enter.resultCode())) {
            // 代次落后（切主刚发生）：只提示客户端稍后重试，网关已按路由刷新；不自动重发进房。
            send(cmd, busyMessage(), session);
            return true;
        }
        send(cmd, Message.create()
                .putInt("resultConst", enter.joined() ? 0 : RoomResultConst.ROOM_NOT_FOUND)
                .putString("resultMsg", enter.joined() ? "" : enter.resultCode()), session);
        return true;
    }

    /** 会话断开：把玩家从房间侧标记离线（对局中会启动宽限计时）。 */
    public void onSessionClose(long userId) {
        RoomManager manager = RoomRuntime.manager().orElse(null);
        if (manager != null) {
            manager.offline(userId);
        }
    }

    // ---------------------------------------------------------------- 内部

    /**
     * 房间 actor 完成后再回到会话 lane 回包。
     *
     * <p><b>为什么必须回到会话 lane</b>：{@code sendCmdPbResponse} 与请求处理共用同一会话的
     * 下行队列；在 actor 线程上直接写会让同一会话的两条下行竞争。这里用引擎的
     * {@code sessionRequestExecutor} 重新投递。
     */
    private void onSession(String cmd, Session session, Runnable task) {
        try {
            server.sessionRequestExecutor().submit(session.getSessionIdKey(), task);
        } catch (RuntimeException e) {
            // 会话已关闭：回包没有意义，任务本身已经执行完（房间状态已改）。
            EngineLogger.defaultLog.warn("<RoomCommandListeners> 会话已不可用，跳过回包 cmd={} session={}",
                    cmd, session);
        }
    }

    private RoomManager requireManager(String cmd, Session session) {
        RoomManager manager = RoomRuntime.manager().orElse(null);
        if (manager == null) {
            EngineLogger.defaultLog.warn("<RoomCommandListeners> 房间运行时未就绪，cmd={} session={}", cmd, session);
            send(cmd, busyMessage(), session);
        }
        return manager;
    }

    private static Message busyMessage() {
        return Message.create()
                .putInt("resultConst", RoomResultConst.ROOM_BUSY)
                .putString("resultMsg", "房间忙，请稍后重试");
    }

    private void send(String cmd, Message response, Session session) {
        server.sendCmdPbResponse(cmd, response, Collections.singletonList(session));
    }

    /**
     * 取「这条会话登录的用户」；取不到记 WARN 并返回 {@code null}（调用方直接 return）。
     *
     * <p>不抛异常：会话在「刚登录但属性还没绑上」的极短窗口里收到业务命令是可能的，
     * 客户端重发即可；把它当异常只会制造 ERROR 噪音。
     */
    private static User requireLogin(String cmd, Session session) {
        if (!session.isValidated()) {
            EngineLogger.defaultLog.warn("<RoomCommandListeners> 会话未验证，忽略命令。cmd={} session={}", cmd,
                    session);
            return null;
        }
        User user = session.getPropValue(User.class);
        if (user == null) {
            EngineLogger.defaultLog.warn("<RoomCommandListeners> 会话上没有 User，忽略命令。cmd={} session={}",
                    cmd, session);
        }
        return user;
    }
}
