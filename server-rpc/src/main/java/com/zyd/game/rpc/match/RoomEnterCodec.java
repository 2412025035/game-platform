package com.zyd.game.rpc.match;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;

import com.zyd.game.rpc.peer.contract.PeerMethodCodec;

/**
 * {@link RoomContract#enter} 的<b>手写二进制编解码</b>（线格式就是这段代码）。
 *
 * <h2>线格式</h2>
 * <pre>
 * 请求： [byte ver=2][str requestId][long userId][int zoneId][str roomId][str roomType][long leaseEpoch]
 * 应答： [byte ver=1][byte joined][int seat][str resultCode]
 * </pre>
 *
 * <p>请求版本 2 起带 {@code leaseEpoch}（切主代次校验）。版本 1 不再接受：两端必须同时上线，
 * 旧调用方发来的载荷会明确报「版本不支持」而不是被当成代次 0 放过。
 *
 * <p>与 {@link MatchJoinCodec} 同规：长度前缀先比上限再分配；解码要求没有剩余字节，
 * 多余字节说明两端版本不一致。
 *
 * <p><b>并发</b>：无状态，可共享。
 */
public final class RoomEnterCodec implements PeerMethodCodec {

    /** 请求版本；改请求字段必须 +1，且两端同时上线。 */
    public static final byte REQUEST_VERSION = 2;

    /** 应答版本；与请求版本分开，只改一侧时不必推进另一侧。 */
    public static final byte REPLY_VERSION = 1;

    @Override
    public byte[] encodeRequest(Object[] arguments) {
        if (arguments == null || arguments.length != 1 || !(arguments[0] instanceof RoomEnterRequest request)) {
            throw new IllegalArgumentException("enter 只接受一个 RoomEnterRequest 参数，实际："
                    + (arguments == null ? "null" : arguments.length + " 个参数"));
        }
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(128);
        try (DataOutputStream out = new DataOutputStream(buffer)) {
            out.writeByte(REQUEST_VERSION);
            MatchWire.writeString(out, request.requestId(), MatchWire.MAX_REQUEST_ID_BYTES, "requestId");
            out.writeLong(request.userId());
            out.writeInt(request.zoneId());
            MatchWire.writeString(out, request.roomId(), MatchWire.MAX_REQUEST_ID_BYTES, "roomId");
            MatchWire.writeString(out, request.roomType(), MatchWire.MAX_ROOM_TYPE_BYTES, "roomType");
            out.writeLong(request.leaseEpoch());
        } catch (IOException e) {
            throw new IllegalStateException("编码进房请求失败（内存流不该抛 IOException）", e);
        }
        return buffer.toByteArray();
    }

    @Override
    public Object[] decodeRequest(byte[] payload) {
        if (payload == null || payload.length == 0) {
            throw new IllegalArgumentException("进房请求载荷为空");
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(payload))) {
            requireVersion(in, REQUEST_VERSION);
            String requestId = MatchWire.readString(in, MatchWire.MAX_REQUEST_ID_BYTES, "requestId");
            long userId = in.readLong();
            int zoneId = in.readInt();
            String roomId = MatchWire.readString(in, MatchWire.MAX_REQUEST_ID_BYTES, "roomId");
            String roomType = MatchWire.readString(in, MatchWire.MAX_ROOM_TYPE_BYTES, "roomType");
            long leaseEpoch = in.readLong();
            MatchWire.requireNoTrailingBytes(in);
            return new Object[] {new RoomEnterRequest(requestId, userId, zoneId, roomId, roomType, leaseEpoch)};
        } catch (IOException e) {
            throw new IllegalArgumentException("进房请求载荷被截断：" + e.getMessage(), e);
        }
    }

    @Override
    public byte[] encodeReply(Object result) {
        if (!(result instanceof RoomEnterReply reply)) {
            throw new IllegalArgumentException("enter 的返回值必须是 RoomEnterReply，实际："
                    + (result == null ? "null" : result.getClass().getName()));
        }
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(64);
        try (DataOutputStream out = new DataOutputStream(buffer)) {
            out.writeByte(REPLY_VERSION);
            out.writeByte(reply.joined() ? 1 : 0);
            out.writeInt(reply.seat());
            MatchWire.writeString(out, reply.resultCode(), MatchWire.MAX_REASON_BYTES, "resultCode");
        } catch (IOException e) {
            throw new IllegalStateException("编码进房响应失败（内存流不该抛 IOException）", e);
        }
        return buffer.toByteArray();
    }

    @Override
    public Object decodeReply(byte[] payload) {
        if (payload == null || payload.length == 0) {
            throw new IllegalArgumentException("进房响应载荷为空");
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(payload))) {
            requireVersion(in, REPLY_VERSION);
            boolean joined = in.readUnsignedByte() != 0;
            int seat = in.readInt();
            String resultCode = MatchWire.readString(in, MatchWire.MAX_REASON_BYTES, "resultCode");
            MatchWire.requireNoTrailingBytes(in);
            return new RoomEnterReply(joined, seat, resultCode);
        } catch (IOException e) {
            throw new IllegalArgumentException("进房响应载荷被截断：" + e.getMessage(), e);
        }
    }

    private static void requireVersion(DataInputStream in, byte expected) throws IOException {
        int version = in.readUnsignedByte();
        if (version != expected) {
            throw new IllegalArgumentException("进房载荷版本不支持：" + version + "（本端是 " + expected
                    + "；两端必须同时上线）");
        }
    }
}
