package com.zyd.game.rpc.match;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;

import com.zyd.game.rpc.peer.contract.PeerMethodCodec;

/**
 * {@link RoomContract#nextRound} 的手写二进制编解码。
 *
 * <h2>线格式</h2>
 * <pre>
 * 请求： [byte ver=2][str requestId][str roomId][long userId][long leaseEpoch]
 * 应答： [byte ver=1][byte accepted][str resultCode]
 * </pre>
 *
 * <p>再来一局投票的语义化请求。
 *
 * <p><b>并发</b>：无状态，可共享。
 */
public final class RoomNextRoundCodec implements PeerMethodCodec {

    /** 请求版本；改请求字段必须 +1，且两端同时上线。 */
    public static final byte REQUEST_VERSION = 2;

    @Override
    public byte[] encodeRequest(Object[] arguments) {
        if (arguments == null || arguments.length != 1 || !(arguments[0] instanceof RoomNextRoundRequest request)) {
            throw new IllegalArgumentException("nextRound 只接受一个 RoomNextRoundRequest 参数，实际："
                    + (arguments == null ? "null" : arguments.length + " 个参数"));
        }
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(64);
        try (DataOutputStream out = new DataOutputStream(buffer)) {
            out.writeByte(REQUEST_VERSION);
            MatchWire.writeString(out, request.requestId(), MatchWire.MAX_REQUEST_ID_BYTES, "requestId");
            MatchWire.writeString(out, request.roomId(), MatchWire.MAX_REQUEST_ID_BYTES, "roomId");
            out.writeLong(request.userId());
            out.writeLong(request.leaseEpoch());
        } catch (IOException e) {
            throw new IllegalStateException("编码 nextRound 请求失败（内存流不该抛 IOException）", e);
        }
        return buffer.toByteArray();
    }

    @Override
    public Object[] decodeRequest(byte[] payload) {
        if (payload == null || payload.length == 0) {
            throw new IllegalArgumentException("nextRound 请求载荷为空");
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(payload))) {
            int version = in.readUnsignedByte();
            if (version != REQUEST_VERSION) {
                throw new IllegalArgumentException("nextRound 请求载荷版本不支持：" + version
                        + "（本端是 " + REQUEST_VERSION + "；两端必须同时上线）");
            }
            String requestId = MatchWire.readString(in, MatchWire.MAX_REQUEST_ID_BYTES, "requestId");
            String roomId = MatchWire.readString(in, MatchWire.MAX_REQUEST_ID_BYTES, "roomId");
            long userId = in.readLong();
            long leaseEpoch = in.readLong();
            MatchWire.requireNoTrailingBytes(in);
            return new Object[] {new RoomNextRoundRequest(requestId, roomId, userId, leaseEpoch)};
        } catch (IOException e) {
            throw new IllegalArgumentException("nextRound 请求载荷被截断：" + e.getMessage(), e);
        }
    }

    @Override
    public byte[] encodeReply(Object result) {
        return RoomReplyWire.encode(result, "nextRound");
    }

    @Override
    public Object decodeReply(byte[] payload) {
        return RoomReplyWire.decode(payload, "nextRound");
    }
}
