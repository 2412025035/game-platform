package com.zyd.game.crossserver.ticket;

import java.util.regex.Pattern;

import com.zyd.game.misc.key.RoomTicketKeys;
import com.zyd.game.protobuf.support.ProtobufDescriptorPool;
import com.zyd.game.protobuf.support.ProtobufMessage;

/**
 * <b>一次性房间票据的值对象与线格式编解码</b>（路径 B，P4）。
 *
 * <h2>与 proto 的关系</h2>
 * 定义见 {@code proto/com/zyd/game/crossserver/ticket/room_ticket.proto}，
 * 名字与字段号冻结；本类用 {@link ProtobufMessage} 按描述符动态读写，不生成 Java 类。
 * 描述符由运行方从 {@code proto/.../ds/room_ticket.ds} 加载到
 * {@link ProtobufDescriptorPool}（注意池中 {@code loadFiles} 是整体替换，
 * 必须一次载入全部协议面）。
 *
 * <h2>防重放的分工</h2>
 * 本类只保证「票据本身的字段合法、编解码一一对应」；<b>一次性</b>由 Redis 的
 * {@code GETDEL} 保证（见 {@code RoomTicketStore}）。两者的职责不能混：
 * 只验字段不删键会被同一张票反复消费，只删键不验字段会让伪造的票有机会过关。
 *
 * @param userId       玩家 id（正）
 * @param roomId       房号（非空、无冒号/空白）
 * @param leaseEpoch   房间租约代次（非负）
 * @param expireAtMs   过期时刻（epoch 毫秒，正）
 * @param nonce        一次性随机串（长度 8..128 的字母数字/下划线/短横）
 * @param ratingDigest 匹配评分摘要（可空串）
 */
public record RoomTicket(long userId, String roomId, long leaseEpoch, long expireAtMs,
                         String nonce, String ratingDigest) {

    /** 描述符池里的消息全限定名（与 .proto 的 package + message 一致）。 */
    public static final String MESSAGE_NAME = "com.zyd.game.crossserver.ticket.RoomTicket";

    /** nonce 字符集：只放 URL/key 安全的字符，避免注入其它 Redis 键。 */
    private static final Pattern NONCE = Pattern.compile("[A-Za-z0-9_-]{8,128}");

    public RoomTicket {
        if (userId <= 0) {
            throw new IllegalArgumentException("userId 必须为正：" + userId);
        }
        if (roomId == null || roomId.isBlank() || roomId.indexOf(':') >= 0) {
            throw new IllegalArgumentException("roomId 非法：" + roomId);
        }
        if (leaseEpoch < 0) {
            throw new IllegalArgumentException("leaseEpoch 不能为负：" + leaseEpoch);
        }
        if (expireAtMs <= 0) {
            throw new IllegalArgumentException("expireAtMs 必须为正：" + expireAtMs);
        }
        if (nonce == null || !NONCE.matcher(nonce).matches()) {
            throw new IllegalArgumentException("nonce 非法（需 8..128 位 [A-Za-z0-9_-]）：" + nonce);
        }
        ratingDigest = ratingDigest == null ? "" : ratingDigest;
    }

    /** 这张票在 Redis 里的键：{@code roomticket:<nonce>}。 */
    public String key() {
        return RoomTicketKeys.key(nonce);
    }

    /** 按 protobuf 线格式序列化（值为 RoomTicket 消息）。 */
    public byte[] encode() {
        return toProtobufMessage().toDynamicMessage().toByteArray();
    }    /** 按 protobuf 线格式反序列化；字段非法时抛 {@link IllegalArgumentException}。 */
    public static RoomTicket decode(byte[] payload) {
        if (payload == null || payload.length == 0) {
            throw new IllegalArgumentException("票据载荷为空");
        }
        ProtobufMessage message = ProtobufMessage.create(MESSAGE_NAME, payload);
        long userId = message.getLong("userId");
        String roomId = message.getString("roomId");
        long leaseEpoch = message.getLong("leaseEpoch");
        long expireAtMs = message.getLong("expireAtMs");
        String nonce = message.getString("nonce");
        String ratingDigest = message.getString("ratingDigest");
        return new RoomTicket(userId, roomId, leaseEpoch, expireAtMs, nonce, ratingDigest);
    }

    /** 转成动态 protobuf 消息（供需要按字段名读值的调用方）。 */
    public ProtobufMessage toProtobufMessage() {
        ProtobufMessage message = ProtobufMessage.create(MESSAGE_NAME);
        message.putLong("userId", userId);
        message.putString("roomId", roomId);
        message.putLong("leaseEpoch", leaseEpoch);
        message.putLong("expireAtMs", expireAtMs);
        message.putString("nonce", nonce);
        message.putString("ratingDigest", ratingDigest);
        return message;
    }

    /** 用于日志 / 对账的稳定文本（不含 nonce 之外的敏感信息，票据本身不含凭据）。 */
    @Override
    public String toString() {
        return "RoomTicket[userId=" + userId + " roomId=" + roomId + " leaseEpoch=" + leaseEpoch
                + " expireAtMs=" + expireAtMs + " nonce=" + nonce + " ratingDigest=" + ratingDigest + "]";
    }
}
