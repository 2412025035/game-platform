package com.zyd.game.rpc.account;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

import com.zyd.game.rpc.peer.contract.PeerMethodCodec;

/**
 * {@link UserResolveContract#resolveOrCreate} 的手写二进制编解码。
 *
 * <h2>线格式 v2</h2>
 * <pre>
 * 请求： [byte version=2][long accountId][int zoneId]
 *        [deviceInfo UTF-8][os UTF-8][clientVersion UTF-8]
 * 应答： [byte version=2][int outcomeWireId][long userId][byte created]
 *        [int zoneId][int zoneUnitId][hostPort UTF-8]
 * </pre>
 *
 * <p>字符串一律先写 UTF-8 字节长度并在分配前校验上限；应答尾部字节必须为 0。
 * v2 与 v1 不兼容，网关和游戏服必须同批发布。
 */
public final class UserResolveCodec implements PeerMethodCodec {

    public static final byte VERSION = 2;

    @Override
    public byte[] encodeRequest(Object[] arguments) {
        if (arguments == null || arguments.length != 1 || !(arguments[0] instanceof UserResolveRequest request)) {
            throw new IllegalArgumentException("resolveOrCreate 只接受一个 UserResolveRequest 参数，实际："
                    + (arguments == null ? "null" : arguments.length + " 个参数"));
        }
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(64);
        try (DataOutputStream out = new DataOutputStream(buffer)) {
            out.writeByte(VERSION);
            out.writeLong(request.accountId());
            out.writeInt(request.zoneId());
            writeString(out, request.deviceInfo(), UserResolveRequest.MAX_DEVICE_BYTES, "deviceInfo");
            writeString(out, request.os(), UserResolveRequest.MAX_OS_BYTES, "os");
            writeString(out, request.clientVersion(), UserResolveRequest.MAX_CLIENT_VERSION_BYTES,
                    "clientVersion");
        } catch (IOException e) {
            throw new IllegalStateException("编码 user.resolveOrCreate 请求失败（内存流不该抛 IOException）", e);
        }
        return buffer.toByteArray();
    }

    @Override
    public Object[] decodeRequest(byte[] payload) {
        if (payload == null || payload.length == 0) {
            throw new IllegalArgumentException("user.resolveOrCreate 请求载荷为空");
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(payload))) {
            requireVersion(in);
            long accountId = in.readLong();
            int zoneId = in.readInt();
            String deviceInfo = readString(in, UserResolveRequest.MAX_DEVICE_BYTES, "deviceInfo");
            String os = readString(in, UserResolveRequest.MAX_OS_BYTES, "os");
            String clientVersion = readString(in, UserResolveRequest.MAX_CLIENT_VERSION_BYTES,
                    "clientVersion");
            requireNoTrailingBytes(in, "请求");
            return new Object[] {new UserResolveRequest(accountId, zoneId, deviceInfo, os, clientVersion)};
        } catch (IOException e) {
            throw new IllegalArgumentException("user.resolveOrCreate 请求载荷被截断：" + e.getMessage(), e);
        }
    }

    @Override
    public byte[] encodeReply(Object result) {
        if (!(result instanceof UserResolveReply reply)) {
            throw new IllegalArgumentException("resolveOrCreate 的返回值必须是 UserResolveReply，实际："
                    + (result == null ? "null" : result.getClass().getName()));
        }
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(40);
        try (DataOutputStream out = new DataOutputStream(buffer)) {
            out.writeByte(VERSION);
            out.writeInt(reply.outcome().wireId());
            out.writeLong(reply.userId());
            out.writeByte(reply.created() ? 1 : 0);
            out.writeInt(reply.zoneId());
            out.writeInt(reply.zoneUnitId());
            writeString(out, reply.hostPort(), UserResolveReply.MAX_HOST_PORT_BYTES, "hostPort");
        } catch (IOException e) {
            throw new IllegalStateException("编码 user.resolveOrCreate 应答失败（内存流不该抛 IOException）", e);
        }
        return buffer.toByteArray();
    }

    @Override
    public Object decodeReply(byte[] payload) {
        if (payload == null || payload.length == 0) {
            throw new IllegalArgumentException("user.resolveOrCreate 应答载荷为空");
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(payload))) {
            requireVersion(in);
            UserResolveOutcome outcome = UserResolveOutcome.fromWireId(in.readInt());
            long userId = in.readLong();
            int created = in.readUnsignedByte();
            if (created != 0 && created != 1) {
                throw new IllegalArgumentException("created 只能是 0/1，实际 " + created);
            }
            int zoneId = in.readInt();
            int zoneUnitId = in.readInt();
            String hostPort = readString(in, UserResolveReply.MAX_HOST_PORT_BYTES, "hostPort");
            requireNoTrailingBytes(in, "应答");
            return new UserResolveReply(outcome, userId, created == 1, zoneId, zoneUnitId, hostPort);
        } catch (IOException e) {
            throw new IllegalArgumentException("user.resolveOrCreate 应答载荷被截断：" + e.getMessage(), e);
        }
    }

    private static void writeString(DataOutputStream out, String value, int maxBytes, String field)
            throws IOException {
        byte[] bytes = (value == null ? "" : value).getBytes(StandardCharsets.UTF_8);
        if (bytes.length > maxBytes) {
            throw new IllegalArgumentException(field + " 的 UTF-8 字节数超上限：" + bytes.length + " > " + maxBytes);
        }
        out.writeInt(bytes.length);
        out.write(bytes);
    }

    private static String readString(DataInputStream in, int maxBytes, String field) throws IOException {
        int length = in.readInt();
        if (length < 0 || length > maxBytes) {
            throw new IllegalArgumentException(field + " 的长度非法：" + length + "（上限 " + maxBytes + "）");
        }
        byte[] bytes = new byte[length];
        in.readFully(bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static void requireVersion(DataInputStream in) throws IOException {
        int version = in.readUnsignedByte();
        if (version != VERSION) {
            throw new IllegalArgumentException("user.resolveOrCreate 载荷版本不支持：" + version
                    + "（本端是 " + VERSION + "；两端必须同时上线）");
        }
    }

    private static void requireNoTrailingBytes(DataInputStream in, String what) throws IOException {
        if (in.available() > 0) {
            throw new IllegalArgumentException("user.resolveOrCreate " + what + "载荷尾部还有 "
                    + in.available() + " 字节未消费（两端版本不一致？）");
        }
    }
}
