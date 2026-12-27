package com.zyd.game.rpc.match;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;

import com.zyd.game.rpc.peer.contract.PeerMethodCodec;

/**
 * {@link RoomContract#command} 的手写二进制编解码。
 *
 * <h2>线格式</h2>
 * <pre>
 * 请求： [byte ver=1][str requestId][long userId][str roomId][str cmd][int payloadLen][payload][long leaseEpoch]
 * 应答： [byte ver=1][byte accepted][str resultCode]
 * </pre>
 *
 * <p>载荷长度先比上限再分配（上限 {@value #MAX_PAYLOAD_BYTES}）：长度前缀是攻击面。
 * 解码要求没有剩余字节。
 */
public final class RoomCommandCodec implements PeerMethodCodec {

    public static final byte REQUEST_VERSION = 1;

    public static final byte REPLY_VERSION = 1;

    /** 单条房间命令负载上限（游戏请求消息都很小；4 KiB 足够且能挡住伪造大数）。 */
    public static final int MAX_PAYLOAD_BYTES = 4 * 1024;

    @Override
    public byte[] encodeRequest(Object[] arguments) {
        if (arguments == null || arguments.length != 1 || !(arguments[0] instanceof RoomCommandRequest request)) {
            throw new IllegalArgumentException("command 只接受一个 RoomCommandRequest 参数，实际："
                    + (arguments == null ? "null" : arguments.length + " 个参数"));
        }
        byte[] body = request.payload() == null ? new byte[0] : request.payload();
        if (body.length > MAX_PAYLOAD_BYTES) {
            throw new IllegalArgumentException("payload 超上限：" + body.length + " > " + MAX_PAYLOAD_BYTES);
        }
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(128 + body.length);
        try (DataOutputStream out = new DataOutputStream(buffer)) {
            out.writeByte(REQUEST_VERSION);
            MatchWire.writeString(out, request.requestId(), MatchWire.MAX_REQUEST_ID_BYTES, "requestId");
            out.writeLong(request.userId());
            MatchWire.writeString(out, request.roomId(), MatchWire.MAX_REQUEST_ID_BYTES, "roomId");
            MatchWire.writeString(out, request.cmd(), MatchWire.MAX_REASON_BYTES, "cmd");
            out.writeInt(body.length);
            out.write(body);
            out.writeLong(request.leaseEpoch());
        } catch (IOException e) {
            throw new IllegalStateException("编码房间命令请求失败（内存流不该抛 IOException）", e);
        }
        return buffer.toByteArray();
    }

    @Override
    public Object[] decodeRequest(byte[] payload) {
        if (payload == null || payload.length == 0) {
            throw new IllegalArgumentException("房间命令请求载荷为空");
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(payload))) {
            requireVersion(in, REQUEST_VERSION);
            String requestId = MatchWire.readString(in, MatchWire.MAX_REQUEST_ID_BYTES, "requestId");
            long userId = in.readLong();
            String roomId = MatchWire.readString(in, MatchWire.MAX_REQUEST_ID_BYTES, "roomId");
            String cmd = MatchWire.readString(in, MatchWire.MAX_REASON_BYTES, "cmd");
            int length = in.readInt();
            if (length < 0 || length > MAX_PAYLOAD_BYTES) {
                throw new IllegalArgumentException("payload 长度非法：" + length + "（上限 " + MAX_PAYLOAD_BYTES + "）");
            }
            byte[] body = new byte[length];
            in.readFully(body);
            long leaseEpoch = in.readLong();
            MatchWire.requireNoTrailingBytes(in);
            return new Object[] {new RoomCommandRequest(requestId, userId, roomId, cmd, body, leaseEpoch)};
        } catch (IOException e) {
            throw new IllegalArgumentException("房间命令请求载荷被截断：" + e.getMessage(), e);
        }
    }

    @Override
    public byte[] encodeReply(Object result) {
        if (!(result instanceof RoomCommandReply reply)) {
            throw new IllegalArgumentException("command 的返回值必须是 RoomCommandReply，实际："
                    + (result == null ? "null" : result.getClass().getName()));
        }
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(48);
        try (DataOutputStream out = new DataOutputStream(buffer)) {
            out.writeByte(REPLY_VERSION);
            out.writeByte(reply.accepted() ? 1 : 0);
            MatchWire.writeString(out, reply.resultCode(), MatchWire.MAX_REASON_BYTES, "resultCode");
        } catch (IOException e) {
            throw new IllegalStateException("编码房间命令响应失败（内存流不该抛 IOException）", e);
        }
        return buffer.toByteArray();
    }

    @Override
    public Object decodeReply(byte[] payload) {
        if (payload == null || payload.length == 0) {
            throw new IllegalArgumentException("房间命令响应载荷为空");
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(payload))) {
            requireVersion(in, REPLY_VERSION);
            boolean accepted = in.readUnsignedByte() != 0;
            String resultCode = MatchWire.readString(in, MatchWire.MAX_REASON_BYTES, "resultCode");
            MatchWire.requireNoTrailingBytes(in);
            return new RoomCommandReply(accepted, resultCode);
        } catch (IOException e) {
            throw new IllegalArgumentException("房间命令响应载荷被截断：" + e.getMessage(), e);
        }
    }

    private static void requireVersion(DataInputStream in, byte expected) throws IOException {
        int version = in.readUnsignedByte();
        if (version != expected) {
            throw new IllegalArgumentException("房间命令载荷版本不支持：" + version + "（本端是 " + expected
                    + "；两端必须同时上线）");
        }
    }
}
