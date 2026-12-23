package com.zyd.game.rpc.match;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;

import com.zyd.game.rpc.peer.contract.PeerMethodCodec;

/**
 * {@link MatchContract#join} 的<b>手写二进制编解码</b>（线格式就是这段代码）。
 *
 * <h2>线格式</h2>
 * <pre>
 * 请求： [byte ver=1][str requestId][long userId][int zoneId][str roomType][int rating][long enqueuedAtMs]
 * 应答： [byte ver=1][byte accepted][int position][str reason]
 * </pre>
 *
 * <p><b>每一段都先比上限再分配</b>：长度前缀是攻击面，不校验就 {@code new byte[len]}，
 * 一个伪造的 {@code 0x7fffffff} 能让对端分配 2GB。解码还要求<b>没有剩余字节</b>：
 * 多余字节说明两端版本不一致，静默忽略会让新字段永远读成默认值。
 *
 * <p><b>并发</b>：无状态，可共享。
 */
public final class MatchJoinCodec implements PeerMethodCodec {

    /** 请求版本；改请求字段必须 +1，且两端同时上线。 */
    public static final byte REQUEST_VERSION = 1;

    /** 应答版本；与请求版本分开，只改一侧时不必推进另一侧。 */
    public static final byte REPLY_VERSION = 1;

    @Override
    public byte[] encodeRequest(Object[] arguments) {
        if (arguments == null || arguments.length != 1 || !(arguments[0] instanceof MatchJoinRequest request)) {
            throw new IllegalArgumentException("join 只接受一个 MatchJoinRequest 参数，实际："
                    + (arguments == null ? "null" : arguments.length + " 个参数"));
        }
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(128);
        try (DataOutputStream out = new DataOutputStream(buffer)) {
            out.writeByte(REQUEST_VERSION);
            MatchWire.writeString(out, request.requestId(), MatchWire.MAX_REQUEST_ID_BYTES, "requestId");
            out.writeLong(request.userId());
            out.writeInt(request.zoneId());
            MatchWire.writeString(out, request.roomType(), MatchWire.MAX_ROOM_TYPE_BYTES, "roomType");
            out.writeInt(request.rating());
            out.writeLong(request.enqueuedAtMs());
        } catch (IOException e) {
            throw new IllegalStateException("编码匹配入队请求失败（内存流不该抛 IOException）", e);
        }
        return buffer.toByteArray();
    }

    @Override
    public Object[] decodeRequest(byte[] payload) {
        if (payload == null || payload.length == 0) {
            throw new IllegalArgumentException("匹配入队请求载荷为空");
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(payload))) {
            requireVersion(in, REQUEST_VERSION);
            String requestId = MatchWire.readString(in, MatchWire.MAX_REQUEST_ID_BYTES, "requestId");
            long userId = in.readLong();
            int zoneId = in.readInt();
            String roomType = MatchWire.readString(in, MatchWire.MAX_ROOM_TYPE_BYTES, "roomType");
            int rating = in.readInt();
            long enqueuedAtMs = in.readLong();
            MatchWire.requireNoTrailingBytes(in);
            return new Object[] {new MatchJoinRequest(requestId, userId, zoneId, roomType, rating, enqueuedAtMs)};
        } catch (IOException e) {
            throw new IllegalArgumentException("匹配入队请求载荷被截断：" + e.getMessage(), e);
        }
    }

    @Override
    public byte[] encodeReply(Object result) {
        if (!(result instanceof MatchJoinReply reply)) {
            throw new IllegalArgumentException("join 的返回值必须是 MatchJoinReply，实际："
                    + (result == null ? "null" : result.getClass().getName()));
        }
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(64);
        try (DataOutputStream out = new DataOutputStream(buffer)) {
            out.writeByte(REPLY_VERSION);
            out.writeByte(reply.accepted() ? 1 : 0);
            out.writeInt(reply.position());
            MatchWire.writeString(out, reply.reason(), MatchWire.MAX_REASON_BYTES, "reason");
        } catch (IOException e) {
            throw new IllegalStateException("编码匹配入队响应失败（内存流不该抛 IOException）", e);
        }
        return buffer.toByteArray();
    }

    @Override
    public Object decodeReply(byte[] payload) {
        if (payload == null || payload.length == 0) {
            throw new IllegalArgumentException("匹配入队响应载荷为空");
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(payload))) {
            requireVersion(in, REPLY_VERSION);
            boolean accepted = in.readUnsignedByte() != 0;
            int position = in.readInt();
            String reason = MatchWire.readString(in, MatchWire.MAX_REASON_BYTES, "reason");
            MatchWire.requireNoTrailingBytes(in);
            return new MatchJoinReply(accepted, position, reason);
        } catch (IOException e) {
            throw new IllegalArgumentException("匹配入队响应载荷被截断：" + e.getMessage(), e);
        }
    }

    private static void requireVersion(DataInputStream in, byte expected) throws IOException {
        int version = in.readUnsignedByte();
        if (version != expected) {
            throw new IllegalArgumentException("匹配入队载荷版本不支持：" + version + "（本端是 " + expected
                    + "；两端必须同时上线）");
        }
    }
}
