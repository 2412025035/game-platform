package com.zyd.game.rpc.account;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;

import com.zyd.game.rpc.peer.contract.PeerMethodCodec;

/**
 * {@link UserResolveContract#resolveOrCreate} 的手写二进制编解码。
 *
 * <h2>线格式（版本 1）</h2>
 * <pre>
 * 请求： [byte version=1][long accountId][int zoneId]
 * 应答： [byte version=1][long userId][byte created][int zoneId][int zoneUnitId]
 * </pre>
 *
 * <p><b>并发</b>：无状态，可共享。
 */
public final class UserResolveCodec implements PeerMethodCodec {

    /** 线格式版本；改字段必须 +1，且两端同时上线。 */
    public static final byte VERSION = 1;

    @Override
    public byte[] encodeRequest(Object[] arguments) {
        if (arguments == null || arguments.length != 1 || !(arguments[0] instanceof UserResolveRequest request)) {
            throw new IllegalArgumentException("resolveOrCreate 只接受一个 UserResolveRequest 参数，实际："
                    + (arguments == null ? "null" : arguments.length + " 个参数"));
        }
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(16);
        try (DataOutputStream out = new DataOutputStream(buffer)) {
            out.writeByte(VERSION);
            out.writeLong(request.accountId());
            out.writeInt(request.zoneId());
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
            requireNoTrailingBytes(in, "请求");
            return new Object[] {new UserResolveRequest(accountId, zoneId)};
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
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(24);
        try (DataOutputStream out = new DataOutputStream(buffer)) {
            out.writeByte(VERSION);
            out.writeLong(reply.userId());
            out.writeByte(reply.created() ? 1 : 0);
            out.writeInt(reply.zoneId());
            out.writeInt(reply.zoneUnitId());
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
            long userId = in.readLong();
            int created = in.readUnsignedByte();
            if (created != 0 && created != 1) {
                throw new IllegalArgumentException("created 只能是 0/1，实际 " + created);
            }
            int zoneId = in.readInt();
            int zoneUnitId = in.readInt();
            requireNoTrailingBytes(in, "应答");
            return new UserResolveReply(userId, created == 1, zoneId, zoneUnitId);
        } catch (IOException e) {
            throw new IllegalArgumentException("user.resolveOrCreate 应答载荷被截断：" + e.getMessage(), e);
        }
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
