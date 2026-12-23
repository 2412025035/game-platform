package com.zyd.game.rpc.match;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;

import com.zyd.game.rpc.peer.contract.PeerMethodCodec;

/**
 * {@link MatchContract#cancel} 的<b>手写二进制编解码</b>（线格式就是这段代码）。
 *
 * <h2>线格式</h2>
 * <pre>
 * 请求： [byte ver=1][str requestId][long userId][str roomType][int ratingBucket]
 * 应答： [byte ver=1][byte cancelled][str reason]
 * </pre>
 *
 * <p><b>每一段都先比上限再分配</b>：长度前缀是攻击面，读侧必须先比上限再分配。
 * 解码还要求<b>没有剩余字节</b>：多余字节说明两端版本不一致。
 *
 * <p><b>并发</b>：无状态，可共享。
 */
public final class MatchCancelCodec implements PeerMethodCodec {

    /** 请求版本；改请求字段必须 +1，且两端同时上线。 */
    public static final byte REQUEST_VERSION = 1;

    /** 应答版本；与请求版本分开，只改一侧时不必推进另一侧。 */
    public static final byte REPLY_VERSION = 1;

    @Override
    public byte[] encodeRequest(Object[] arguments) {
        if (arguments == null || arguments.length != 1 || !(arguments[0] instanceof MatchCancelRequest request)) {
            throw new IllegalArgumentException("cancel 只接受一个 MatchCancelRequest 参数，实际："
                    + (arguments == null ? "null" : arguments.length + " 个参数"));
        }
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(96);
        try (DataOutputStream out = new DataOutputStream(buffer)) {
            out.writeByte(REQUEST_VERSION);
            MatchWire.writeString(out, request.requestId(), MatchWire.MAX_REQUEST_ID_BYTES, "requestId");
            out.writeLong(request.userId());
            MatchWire.writeString(out, request.roomType(), MatchWire.MAX_ROOM_TYPE_BYTES, "roomType");
            out.writeInt(request.ratingBucket());
        } catch (IOException e) {
            throw new IllegalStateException("编码匹配取消请求失败（内存流不该抛 IOException）", e);
        }
        return buffer.toByteArray();
    }

    @Override
    public Object[] decodeRequest(byte[] payload) {
        if (payload == null || payload.length == 0) {
            throw new IllegalArgumentException("匹配取消请求载荷为空");
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(payload))) {
            requireVersion(in, REQUEST_VERSION);
            String requestId = MatchWire.readString(in, MatchWire.MAX_REQUEST_ID_BYTES, "requestId");
            long userId = in.readLong();
            String roomType = MatchWire.readString(in, MatchWire.MAX_ROOM_TYPE_BYTES, "roomType");
            int ratingBucket = in.readInt();
            MatchWire.requireNoTrailingBytes(in);
            return new Object[] {new MatchCancelRequest(requestId, userId, roomType, ratingBucket)};
        } catch (IOException e) {
            throw new IllegalArgumentException("匹配取消请求载荷被截断：" + e.getMessage(), e);
        }
    }

    @Override
    public byte[] encodeReply(Object result) {
        if (!(result instanceof MatchCancelReply reply)) {
            throw new IllegalArgumentException("cancel 的返回值必须是 MatchCancelReply，实际："
                    + (result == null ? "null" : result.getClass().getName()));
        }
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(48);
        try (DataOutputStream out = new DataOutputStream(buffer)) {
            out.writeByte(REPLY_VERSION);
            out.writeByte(reply.cancelled() ? 1 : 0);
            MatchWire.writeString(out, reply.reason(), MatchWire.MAX_REASON_BYTES, "reason");
        } catch (IOException e) {
            throw new IllegalStateException("编码匹配取消响应失败（内存流不该抛 IOException）", e);
        }
        return buffer.toByteArray();
    }

    @Override
    public Object decodeReply(byte[] payload) {
        if (payload == null || payload.length == 0) {
            throw new IllegalArgumentException("匹配取消响应载荷为空");
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(payload))) {
            requireVersion(in, REPLY_VERSION);
            boolean cancelled = in.readUnsignedByte() != 0;
            String reason = MatchWire.readString(in, MatchWire.MAX_REASON_BYTES, "reason");
            MatchWire.requireNoTrailingBytes(in);
            return new MatchCancelReply(cancelled, reason);
        } catch (IOException e) {
            throw new IllegalArgumentException("匹配取消响应载荷被截断：" + e.getMessage(), e);
        }
    }

    private static void requireVersion(DataInputStream in, byte expected) throws IOException {
        int version = in.readUnsignedByte();
        if (version != expected) {
            throw new IllegalArgumentException("匹配取消载荷版本不支持：" + version + "（本端是 " + expected
                    + "；两端必须同时上线）");
        }
    }
}
