package com.zyd.game.gameserver.module.room;

import java.util.Collections;
import java.util.List;

import com.zyd.game.engine.api.ServerContext;
import com.zyd.game.engine.api.extension.request.pb.ListenCmdPbRequest;
import com.zyd.game.engine.api.log.EngineLogger;
import com.zyd.game.engine.api.session.Session;
import com.zyd.game.gameserver.module.room.runtime.RoomManager;
import com.zyd.game.gameserver.user.User;
import com.zyd.game.misc.room.core.JoinResult;
import com.zyd.game.misc.room.core.RoomResultConst;
import com.zyd.game.protobuf.support.Message;
import com.zyd.game.risk.CommandClass;
import com.zyd.game.risk.CommandType;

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

    private final ServerContext server;

    public RoomCommandListeners(ServerContext server) {
        this.server = server;
    }

    /** {@code 2_0} 建房：房主自动占 0 号座。 */
    @ListenCmdPbRequest(RoomPushLinks.CMD_CREATE)
    public void handleCreate(String cmd, Message requestMsg, Session session) {
        User user = requireLogin(cmd, session);
        if (user == null) {
            return;
        }
        RoomManager manager = requireManager(cmd, session);
        if (manager == null) {
            return;
        }
        String roomType = requestMsg.getString("roomType");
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
    @ListenCmdPbRequest(RoomPushLinks.CMD_JOIN)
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
    @ListenCmdPbRequest(RoomPushLinks.CMD_LEAVE)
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
    @ListenCmdPbRequest(RoomPushLinks.CMD_READY)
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
    @ListenCmdPbRequest(RoomPushLinks.CMD_NEXT_ROUND)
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
        try {
            manager.voteNextRound(roomId, user.getId());
            send(cmd, Message.create().putInt("resultConst", 0), session);
        } catch (IllegalStateException e) {
            send(cmd, busyMessage(), session);
        }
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
