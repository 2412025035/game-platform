package com.zyd.game.rpc.match;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;

import com.zyd.game.rpc.peer.contract.PeerMethodCodec;

/**
 * {@link RoomContract#create} 的<b>手写二进制编解码</b>（线格式就是这段代码）。
 *
 * <h2>线格式</h2>
 * <pre>
 * 请求： [byte ver=1][str requestId][str matchId][str roomType][long ownerUserId]
 * 应答： [byte ver=1][byte created][str roomId][str reason]
 * </pre>
 *
 * <p>与 {@link RoomEnterCodec} 同规：长度前缀先比上限再分配；解码要求没有剩余字节。
 *
 * <p><b>并发</b>：无状态，可共享。
 */
public final class RoomCreateCodec implements PeerMethodCodec {

    /** 请求版本；改请求字段必须 +1，且两端同时上线。 */
    public static final byte REQUEST_VERSION = 1;

    /** 应答版本；与请求版本分开，只改一侧时不必推进另一侧。 */
    public static final byte REPLY_VERSION = 1;

    @Override
    public byte[] encodeRequest(Object[] arguments) {
        if (arguments == null || arguments.length != 1 || !(arguments[0] instanceof RoomCreateRequest request)) {
            throw new IllegalArgumentException("create 只接受一个 RoomCreateRequest 参数，实际："
                    + (arguments == null ? "null" : arguments.length + " 个参数"));
        }
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(128);
        try (DataOutputStream out = new DataOutputStream(buffer)) {
            out.writeByte(REQUEST_VERSION);
            MatchWire.writeString(out, request.requestId(), MatchWire.MAX_REQUEST_ID_BYTES, "requestId");
            MatchWire.writeString(out, request.matchId(), MatchWire.MAX_REQUEST_ID_BYTES, "matchId");
            MatchWire.writeString(out, request.roomType(), MatchWire.MAX_ROOM_TYPE_BYTES, "roomType");
            out.writeLong(request.ownerUserId());
        } catch (IOException e) {
            throw new IllegalStateException("编码建房请求失败（内存流不该抛 IOException）", e);
        }
        return buffer.toByteArray();
    }

    @Override
    public Object[] decodeRequest(byte[] payload) {
        if (payload == null || payload.length == 0) {
            throw new IllegalArgumentException("建房请求载荷为空");
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(payload))) {
            requireVersion(in, REQUEST_VERSION);
            String requestId = MatchWire.readString(in, MatchWire.MAX_REQUEST_ID_BYTES, "requestId");
            String matchId = MatchWire.readString(in, MatchWire.MAX_REQUEST_ID_BYTES, "matchId");
            String roomType = MatchWire.readString(in, MatchWire.MAX_ROOM_TYPE_BYTES, "roomType");
            long ownerUserId = in.readLong();
            MatchWire.requireNoTrailingBytes(in);
            return new Object[] {new RoomCreateRequest(requestId, matchId, roomType, ownerUserId)};
        } catch (IOException e) {
            throw new IllegalArgumentException("建房请求载荷被截断：" + e.getMessage(), e);
        }
    }

    @Override
    public byte[] encodeReply(Object result) {
        if (!(result instanceof RoomCreateReply reply)) {
            throw new IllegalArgumentException("create 的返回值必须是 RoomCreateReply，实际："
                    + (result == null ? "null" : result.getClass().getName()));
        }
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(64);
        try (DataOutputStream out = new DataOutputStream(buffer)) {
            out.writeByte(REPLY_VERSION);
            out.writeByte(reply.created() ? 1 : 0);
            MatchWire.writeString(out, reply.roomId(), MatchWire.MAX_REQUEST_ID_BYTES, "roomId");
            MatchWire.writeString(out, reply.reason(), MatchWire.MAX_REASON_BYTES, "reason");
        } catch (IOException e) {
            throw new IllegalStateException("编码建房响应失败（内存流不该抛 IOException）", e);
        }
        return buffer.toByteArray();
    }

    @Override
    public Object decodeReply(byte[] payload) {
        if (payload == null || payload.length == 0) {
            throw new IllegalArgumentException("建房响应载荷为空");
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(payload))) {
            requireVersion(in, REPLY_VERSION);
            boolean created = in.readUnsignedByte() != 0;
            String roomId = MatchWire.readString(in, MatchWire.MAX_REQUEST_ID_BYTES, "roomId");
            String reason = MatchWire.readString(in, MatchWire.MAX_REASON_BYTES, "reason");
            MatchWire.requireNoTrailingBytes(in);
            return new RoomCreateReply(created, roomId, reason);
        } catch (IOException e) {
            throw new IllegalArgumentException("建房响应载荷被截断：" + e.getMessage(), e);
        }
    }

    private static void requireVersion(DataInputStream in, byte expected) throws IOException {
        int version = in.readUnsignedByte();
        if (version != expected) {
            throw new IllegalArgumentException("建房载荷版本不支持：" + version + "（本端是 " + expected
                    + "；两端必须同时上线）");
        }
    }
}
