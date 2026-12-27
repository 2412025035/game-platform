package com.zyd.game.rpc.match;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;

import com.zyd.game.rpc.peer.contract.PeerMethodCodec;

/**
 * {@link RoomContract#enterByTicket} 的<b>手写二进制编解码</b>（线格式就是这段代码）。
 *
 * <h2>线格式</h2>
 * <pre>
 * 请求： [byte ver=1][str requestId][str nonce][int zoneId]
 * 应答： [byte ver=1][byte joined][int seat][str resultCode][str roomId][long leaseEpoch]
 * </pre>
 *
 * <p>与 {@link RoomEnterCodec} 同规：长度前缀先比上限再分配；解码要求没有剩余字节，
 * 多余字节说明两端版本不一致。
 *
 * <p><b>并发</b>：无状态，可共享。
 */
public final class RoomTicketEnterCodec implements PeerMethodCodec {

    /** 请求版本；改请求字段必须 +1，且两端同时上线。 */
    public static final byte REQUEST_VERSION = 1;

    /** 应答版本；与请求版本分开，只改一侧时不必推进另一侧。 */
    public static final byte REPLY_VERSION = 1;

    @Override
    public byte[] encodeRequest(Object[] arguments) {
        if (arguments == null || arguments.length != 1
                || !(arguments[0] instanceof RoomTicketEnterRequest request)) {
            throw new IllegalArgumentException("enterByTicket 只接受一个 RoomTicketEnterRequest 参数，实际："
                    + (arguments == null ? "null" : arguments.length + " 个参数"));
        }
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(96);
        try (DataOutputStream out = new DataOutputStream(buffer)) {
            out.writeByte(REQUEST_VERSION);
            MatchWire.writeString(out, request.requestId(), MatchWire.MAX_REQUEST_ID_BYTES, "requestId");
            MatchWire.writeString(out, request.nonce(), MatchWire.MAX_REQUEST_ID_BYTES, "nonce");
            out.writeInt(request.zoneId());
        } catch (IOException e) {
            throw new IllegalStateException("编码凭票进房请求失败（内存流不该抛 IOException）", e);
        }
        return buffer.toByteArray();
    }

    @Override
    public Object[] decodeRequest(byte[] payload) {
        if (payload == null || payload.length == 0) {
            throw new IllegalArgumentException("凭票进房请求载荷为空");
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(payload))) {
            requireVersion(in, REQUEST_VERSION);
            String requestId = MatchWire.readString(in, MatchWire.MAX_REQUEST_ID_BYTES, "requestId");
            String nonce = MatchWire.readString(in, MatchWire.MAX_REQUEST_ID_BYTES, "nonce");
            int zoneId = in.readInt();
            MatchWire.requireNoTrailingBytes(in);
            return new Object[] {new RoomTicketEnterRequest(requestId, nonce, zoneId)};
        } catch (IOException e) {
            throw new IllegalArgumentException("凭票进房请求载荷被截断：" + e.getMessage(), e);
        }
    }

    @Override
    public byte[] encodeReply(Object result) {
        if (!(result instanceof RoomTicketEnterReply reply)) {
            throw new IllegalArgumentException("enterByTicket 的返回值必须是 RoomTicketEnterReply，实际："
                    + (result == null ? "null" : result.getClass().getName()));
        }
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(96);
        try (DataOutputStream out = new DataOutputStream(buffer)) {
            out.writeByte(REPLY_VERSION);
            out.writeByte(reply.joined() ? 1 : 0);
            out.writeInt(reply.seat());
            MatchWire.writeString(out, reply.resultCode(), MatchWire.MAX_REASON_BYTES, "resultCode");
            MatchWire.writeString(out, reply.roomId(), MatchWire.MAX_REQUEST_ID_BYTES, "roomId");
            out.writeLong(reply.leaseEpoch());
        } catch (IOException e) {
            throw new IllegalStateException("编码凭票进房响应失败（内存流不该抛 IOException）", e);
        }
        return buffer.toByteArray();
    }

    @Override
    public Object decodeReply(byte[] payload) {
        if (payload == null || payload.length == 0) {
            throw new IllegalArgumentException("凭票进房响应载荷为空");
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(payload))) {
            requireVersion(in, REPLY_VERSION);
            boolean joined = in.readUnsignedByte() != 0;
            int seat = in.readInt();
            String resultCode = MatchWire.readString(in, MatchWire.MAX_REASON_BYTES, "resultCode");
            String roomId = MatchWire.readString(in, MatchWire.MAX_REQUEST_ID_BYTES, "roomId");
            long leaseEpoch = in.readLong();
            MatchWire.requireNoTrailingBytes(in);
            return new RoomTicketEnterReply(joined, seat, resultCode, roomId, leaseEpoch);
        } catch (IOException e) {
            throw new IllegalArgumentException("凭票进房响应载荷被截断：" + e.getMessage(), e);
        }
    }

    private static void requireVersion(DataInputStream in, byte expected) throws IOException {
        int version = in.readUnsignedByte();
        if (version != expected) {
            throw new IllegalArgumentException("凭票进房载荷版本不支持：" + version + "（本端是 " + expected
                    + "；两端必须同时上线）");
        }
    }
}
