package com.zyd.game.rpc.match;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;

/**
 * 房间语义操作共用的应答线格式（{@link RoomCommandReply}）。
 *
 * <h2>线格式</h2>
 * <pre>
 * [byte ver=1][byte accepted][str resultCode]
 * </pre>
 */
final class RoomReplyWire {

    static final byte REPLY_VERSION = 1;

    private RoomReplyWire() {
    }

    static byte[] encode(Object result, String operation) {
        if (!(result instanceof RoomCommandReply reply)) {
            throw new IllegalArgumentException(operation + " 的返回值必须是 RoomCommandReply，实际："
                    + (result == null ? "null" : result.getClass().getName()));
        }
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(48);
        try (DataOutputStream out = new DataOutputStream(buffer)) {
            out.writeByte(REPLY_VERSION);
            out.writeByte(reply.accepted() ? 1 : 0);
            MatchWire.writeString(out, reply.resultCode(), MatchWire.MAX_REASON_BYTES, "resultCode");
        } catch (IOException e) {
            throw new IllegalStateException("编码 " + operation + " 响应失败（内存流不该抛 IOException）", e);
        }
        return buffer.toByteArray();
    }

    static Object decode(byte[] payload, String operation) {
        if (payload == null || payload.length == 0) {
            throw new IllegalArgumentException(operation + " 响应载荷为空");
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(payload))) {
            int version = in.readUnsignedByte();
            if (version != REPLY_VERSION) {
                throw new IllegalArgumentException(operation + " 响应载荷版本不支持：" + version
                        + "（本端是 " + REPLY_VERSION + "；两端必须同时上线）");
            }
            boolean accepted = in.readUnsignedByte() != 0;
            String resultCode = MatchWire.readString(in, MatchWire.MAX_REASON_BYTES, "resultCode");
            MatchWire.requireNoTrailingBytes(in);
            return new RoomCommandReply(accepted, resultCode);
        } catch (IOException e) {
            throw new IllegalArgumentException(operation + " 响应载荷被截断：" + e.getMessage(), e);
        }
    }
}
