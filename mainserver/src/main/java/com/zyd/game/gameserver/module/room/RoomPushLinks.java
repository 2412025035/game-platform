package com.zyd.game.gameserver.module.room;

import com.zyd.game.misc.room.core.SeatState;

import java.util.List;
import java.util.function.Function;

import com.zyd.game.engine.api.ServerContext;
import com.zyd.game.engine.api.session.Session;
import com.zyd.game.gameserver.user.User;
import com.zyd.game.gameserver.user.UserService;
import com.zyd.game.misc.room.core.GameView;
import com.zyd.game.misc.room.core.Room;
import com.zyd.game.misc.room.core.RoomCommands;
import com.zyd.game.misc.room.core.RoomLinks;
import com.zyd.game.misc.room.core.Seat;
import com.zyd.game.misc.room.core.SettlementOutcome;
import com.zyd.game.protobuf.support.Message;

/**
 * <b>房间协议号与消息拼装</b>：把 {@link RoomLinks} 的「发生了什么」翻译成 {@code 2_*} 下行帧。
 *
 * <h2>为什么投影在这里做</h2>
 * 房间核心只产出「事件」与每个观察者的 {@link GameView}，不认识协议字段；
 * 这里按观察者逐条拼 {@code RoomStateNotify}，私有信息（手牌）只来自该观察者自己的视图，
 * 从根本上避免「广播一份全量状态」把别人的底牌带出去。
 *
 * <h2>收件人怎么找</h2>
 * 只发给<b>当前在线</b>的玩家：离线玩家不推送，重连时靠 {@code join}（幂等）拿全量状态。
 * 查在线用户走 {@link UserService#getOnlineUserGetterGlobally()}（本地内存表，不查库）。
 *
 * <p><b>并发</b>：本类无状态；{@link #send} 等由房间 actor 串行调用，底层发送是线程安全的下行队列。
 */
public final class RoomPushLinks implements RoomLinks {

    /** 建房上行。 */
    public static final String CMD_CREATE = RoomCommands.CREATE;
    /** 加入 / 重连上行。 */
    public static final String CMD_JOIN = RoomCommands.JOIN;
    /** 离开上行。 */
    public static final String CMD_LEAVE = RoomCommands.LEAVE;
    /** 准备 / 取消准备上行。 */
    public static final String CMD_READY = RoomCommands.READY;
    /** 再来一局投票上行。 */
    public static final String CMD_NEXT_ROUND = RoomCommands.NEXT_ROUND;
    /** 快速匹配上行（跨服匹配队列）。 */
    public static final String CMD_MATCH = RoomCommands.MATCH;
    /** 取消匹配上行。 */
    public static final String CMD_MATCH_CANCEL = RoomCommands.MATCH_CANCEL;
    /** 全量房间状态下行（推送）。 */
    public static final String CMD_STATE = RoomCommands.STATE;
    /** 本局结算下行（推送）。 */
    public static final String CMD_SETTLEMENT = RoomCommands.SETTLEMENT;
    /** 房间解散下行（推送）。 */
    public static final String CMD_DISMISSED = RoomCommands.DISMISSED;
    /** 快速匹配结果下行（推送）。 */
    public static final String CMD_MATCH_RESULT = RoomCommands.MATCH_RESULT;
    /** 匹配确认 / 等待中下行（推送）。 */
    public static final String CMD_MATCH_ACK = RoomCommands.MATCH_ACK;
    /** 房间错误下行（推送）。 */
    public static final String CMD_ERROR = RoomCommands.ERROR;

    private final ServerContext server;
    private final Function<Long, User> onlineUsers;

    public RoomPushLinks(ServerContext server) {
        this(server, userId -> UserService.instance.getOnlineUserGetterGlobally().apply(userId));
    }

    /**
     * 可注入在线用户查询的重载（用例用）。
     *
     * @param server      引擎上下文
     * @param onlineUsers userId → 在线用户；离线返回 {@code null}
     */
    RoomPushLinks(ServerContext server, Function<Long, User> onlineUsers) {
        this.server = server;
        this.onlineUsers = onlineUsers;
    }

    @Override
    public void send(long userId, String cmd, Object msg) {
        User user = onlineUser(userId);
        if (user == null) {
            return;
        }
        server.sendCmdPbResponse(cmd, (Message) msg, List.of(user));
    }

    @Override
    public void broadcast(String cmd, Object msg) {
        // 插件显式要求「同一条消息发给全房」时才走这里；房间框架自身的下行都走
        // publishState / publishSettlement 的逐座位投影（私有信息不外泄）。
        throw new UnsupportedOperationException("房间框架不提供无条件广播：" + cmd);
    }

    @Override
    public void publishState(Room room) {
        for (Seat seat : room.seats()) {
            if (!seat.seated() || seat.state() == SeatState.OFFLINE) {
                continue;
            }
            User user = onlineUser(seat.userId());
            if (user == null) {
                continue;
            }
            GameView view = room.viewFor(seat.userId());
            Message msg = stateMessage(room, view);
            server.sendCmdPbResponse(CMD_STATE, msg, List.of(user));
        }
    }

    @Override
    public void publishSettlement(Room room, SettlementOutcome outcome) {
        Message msg = Message.create()
                .putString("roomId", room.roomId())
                .putInt("round", room.round())
                .putInt("winnerSeat", outcome.winnerSeat())
                .putString("summary", outcome.summary());
        List<Message> scores = new java.util.ArrayList<>();
        outcome.scoreDeltas().forEach((seat, delta) -> scores.add(Message.create()
                .putInt("seat", seat)
                .putLong("delta", delta)));
        msg.putList("scoreDeltas", scores);
        for (Seat seat : room.seats()) {
            if (seat.seated()) {
                User user = onlineUser(seat.userId());
                if (user != null) {
                    server.sendCmdPbResponse(CMD_SETTLEMENT, msg, List.of(user));
                }
            }
        }
    }

    @Override
    public void publishDismissed(Room room, String reason) {
        Message msg = Message.create()
                .putString("roomId", room.roomId())
                .putString("reason", reason);
        for (Seat seat : room.seats()) {
            if (seat.seated()) {
                User user = onlineUser(seat.userId());
                if (user != null) {
                    server.sendCmdPbResponse(CMD_DISMISSED, msg, List.of(user));
                }
            }
        }
    }

    @Override
    public void publishError(long userId, int resultConst, String message) {
        User user = onlineUser(userId);
        if (user == null) {
            return;
        }
        Message msg = Message.create()
                .putInt("resultConst", resultConst)
                .putString("resultMsg", message == null ? "" : message);
        server.sendCmdPbResponse(CMD_ERROR, msg, List.of(user));
    }

    /** 全量状态：房间元信息 + 座位表 + 该观察者的游戏视图。 */
    static Message stateMessage(Room room, GameView view) {
        Message info = Message.create()
                .putString("roomId", room.roomId())
                .putString("roomType", room.roomType().typeId())
                .putString("gameType", room.roomType().gameType())
                .putString("phase", room.phase().name())
                .putInt("round", room.round())
                .putLong("stateVersion", room.stateVersion())
                .putLong("deadlineMs", room.deadlineMs())
                .putInt("maxSeats", room.seatCount());
        List<Message> seats = new java.util.ArrayList<>();
        for (Seat seat : room.seats()) {
            seats.add(Message.create()
                    .putInt("index", seat.index())
                    .putLong("userId", seat.userId())
                    .putString("state", seat.state().name())
                    .putLong("offlineSinceMs", seat.offlineSinceMs()));
        }
        return Message.create()
                .putMessage("room", info)
                .putList("seats", seats)
                .putByteArray("gameView", view.payload());
    }

    private User onlineUser(long userId) {
        return onlineUsers.apply(userId);
    }

    static void sendTo(ServerContext server, Session session, String cmd, Message msg) {
        server.sendCmdPbResponse(cmd, msg, List.of(session));
    }
}
