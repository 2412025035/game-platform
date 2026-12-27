package com.zyd.game.crossserver.match;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.zyd.game.crossserver.GameServerGateway;
import com.zyd.game.misc.room.core.GameView;
import com.zyd.game.misc.room.core.Room;
import com.zyd.game.misc.room.core.RoomCommands;
import com.zyd.game.misc.room.core.RoomLinks;
import com.zyd.game.misc.room.core.Seat;
import com.zyd.game.misc.room.core.SeatState;
import com.zyd.game.misc.room.core.SettlementOutcome;
import com.zyd.game.protobuf.support.Message;
import com.zyd.game.protobuf.support.ProtobufMappingPool;
import com.zyd.game.protobuf.support.ProtobufMappingPool.ProtobufMappingType;
import com.zyd.game.protobuf.support.ProtobufMessage;

/**
 * <b>跨服房间的推送出口</b>：把房间核心的事件编码成 {@code 2_*} 投影，经
 * {@link GameServerGateway} 的通道 C（可丢通知）回源到玩家所在的游戏服。
 *
 * <p><b>为什么走通道 C 而不是 A/B</b>：房间状态、结算、解散都是「在线实时推送」，
 * 离线或失败就该丢（重连后由进房重放全量状态恢复）。用通道 B（实时动作）会为每条推送
 * 等一个回执，把房间 actor 拖在游戏服的响应上；用通道 A（邮件）则会把推送变成离线补偿。
 *
 * <p><b>玩家在哪个区服</b>：房间核心只知道 {@code userId}，区服由入房时记下的
 * {@code userId → zoneId} 决定。没有区服就无法寻址，推送直接丢弃。
 *
 * <p><b>为什么消息类从映射池查</b>：下行消息必须按协议描述符建（可序列化），
 * {@code Message.create()} 是 {@code HashMessage}，没有描述符、序列化会抛异常。
 *
 * <p><b>为什么 {@code broadcast} 抛异常</b>：与游戏服本地实现一致 —— 房间框架自身只做逐座位
 * 投影，无条件的「同一消息发全房」会把私有信息（手牌）泄给同桌。
 */
final class CrossRoomLinks implements RoomLinks {

    /** 游戏内消息（插件自己的 {@code 3_*} 命令）：由插件给出已编码的消息。 */
    static final String EVENT_ROOM_GAME = "room.game";

    private final GameServerGateway gateway;

    /** userId → 所在区服；由 {@link DdzRoomUnit} 在入房时维护。 */
    private final Map<Long, Integer> zoneOfUser;

    CrossRoomLinks(GameServerGateway gateway, Map<Long, Integer> zoneOfUser) {
        this.gateway = gateway;
        this.zoneOfUser = zoneOfUser;
    }

    @Override
    public void send(long userId, String cmd, Object msg) {
        // 插件给的是自己协议里已建好的消息：原样序列化，外层只带 cmd 供游戏服路由。
        Integer zoneId = zoneOfUser.get(userId);
        if (zoneId == null || !(msg instanceof Message inner)) {
            return;
        }
        byte[] payload = encode(inner);
        gateway.notify(zoneId, userId, EVENT_ROOM_GAME + ":" + cmd, payload);
    }

    @Override
    public void broadcast(String cmd, Object msg) {
        throw new UnsupportedOperationException("房间框架不提供无条件广播：" + cmd);
    }

    @Override
    public void publishState(Room room) {
        for (Seat seat : room.seats()) {
            if (!seat.seated() || seat.state() == SeatState.OFFLINE) {
                continue;
            }
            notifyUser(seat.userId(), RoomCommands.STATE, stateMessage(room, room.viewFor(seat.userId())));
        }
    }

    @Override
    public void publishSettlement(Room room, SettlementOutcome outcome) {
        Message msg = response(RoomCommands.SETTLEMENT)
                .putString("roomId", room.roomId())
                .putInt("round", room.round())
                .putInt("winnerSeat", outcome.winnerSeat())
                .putString("summary", outcome.summary());
        List<Message> scores = new ArrayList<>();
        outcome.scoreDeltas().forEach((seat, delta) -> scores.add(Message.create()
                .putInt("seat", seat)
                .putLong("delta", delta)));
        msg.putList("scoreDeltas", scores);
        for (Seat seat : room.seats()) {
            if (seat.seated()) {
                notifyUser(seat.userId(), RoomCommands.SETTLEMENT, msg);
            }
        }
    }

    @Override
    public void publishDismissed(Room room, String reason) {
        Message msg = response(RoomCommands.DISMISSED)
                .putString("roomId", room.roomId())
                .putString("reason", reason);
        for (Seat seat : room.seats()) {
            if (seat.seated()) {
                notifyUser(seat.userId(), RoomCommands.DISMISSED, msg);
            }
        }
    }

    @Override
    public void publishError(long userId, int resultConst, String message) {
        notifyUser(userId, RoomCommands.ERROR, response(RoomCommands.ERROR)
                .putInt("resultConst", resultConst)
                .putString("resultMsg", message == null ? "" : message));
    }

    private void notifyUser(long userId, String event, Message payload) {
        Integer zoneId = zoneOfUser.get(userId);
        if (zoneId == null) {
            // 没记下区服就无从寻址：宁可丢一条推送，也不要投到错的区服。
            return;
        }
        gateway.notify(zoneId, userId, event, encode(payload));
    }

    /** 全量状态投影：房间元信息 + 座位表 + 该观察者的游戏视图（字段与游戏服本地实现一致）。 */
    private static Message stateMessage(Room room, GameView view) {
        Message info = Message.create()
                .putString("roomId", room.roomId())
                .putString("roomType", room.roomType().typeId())
                .putString("gameType", room.roomType().gameType())
                .putString("phase", room.phase().name())
                .putInt("round", room.round())
                .putLong("stateVersion", room.stateVersion())
                .putLong("deadlineMs", room.deadlineMs())
                .putInt("maxSeats", room.seatCount());
        List<Message> seats = new ArrayList<>();
        for (Seat seat : room.seats()) {
            seats.add(Message.create()
                    .putInt("index", seat.index())
                    .putLong("userId", seat.userId())
                    .putString("state", seat.state().name())
                    .putLong("offlineSinceMs", seat.offlineSinceMs()));
        }
        return response(RoomCommands.STATE)
                .putMessage("room", info)
                .putList("seats", seats)
                .putByteArray("gameView", view.payload());
    }

    /** 按 cmd 建出可序列化的下行消息（描述符来自映射池）。 */
    private static Message response(String cmd) {
        String msgClsName = ProtobufMappingPool.instance.getMsgClsName(ProtobufMappingType.RESPONSE, cmd);
        if (msgClsName == null) {
            throw new IllegalStateException("cmd 没有对应的下行消息定义: " + cmd);
        }
        return ProtobufMessage.create(msgClsName);
    }

    /** {@link Message} 没有单次 encode：按声明长度写出到内存流。 */
    private static byte[] encode(Message message) {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(message.getSerializedSize());
        message.writeTo(buffer);
        return buffer.toByteArray();
    }
}
