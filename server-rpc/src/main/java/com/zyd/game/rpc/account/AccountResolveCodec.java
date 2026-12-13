package com.zyd.game.rpc.account;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

import com.zyd.game.rpc.peer.contract.PeerMethodCodec;

/**
 * {@link AccountContract#resolveOrCreate} 的手写二进制编解码（线格式就是这段代码）。
 *
 * <h2>线格式（版本 1）</h2>
 * <pre>
 * 请求： [byte version=1][int platformLen][platform UTF-8][int channelId][int thirdLen][thirdAccount UTF-8]
 * 应答 v2： [byte version=2][long accountId][byte created][byte hadAuth][byte adult]
 * </pre>
 *
 * <p><b>长度必须先校验</b>：长度前缀是攻击面，不校验就 {@code new byte[len]}，
 * 一个伪造的大数字就能让对端分配巨量内存。
 *
 * <p><b>并发</b>：无状态，可共享。
 */
public final class AccountResolveCodec implements PeerMethodCodec {

    /** v2 增加 hadAuth/adult；与 v1 不兼容，网关和游戏服必须同批发布。 */
    public static final byte VERSION = 2;

    @Override
    public byte[] encodeRequest(Object[] arguments) {
        if (arguments == null || arguments.length != 1 || !(arguments[0] instanceof AccountResolveRequest request)) {
            throw new IllegalArgumentException("resolveOrCreate 只接受一个 AccountResolveRequest 参数，实际："
                    + (arguments == null ? "null" : arguments.length + " 个参数"));
        }
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(48);
        try (DataOutputStream out = new DataOutputStream(buffer)) {
            out.writeByte(VERSION);
            writeString(out, request.platform(), AccountResolveRequest.MAX_PLATFORM_BYTES, "platform");
            out.writeInt(request.channelId());
            writeString(out, request.thirdAccount(), AccountResolveRequest.MAX_THIRD_ACCOUNT_BYTES,
                    "thirdAccount");
        } catch (IOException e) {
            throw new IllegalStateException("编码 account.resolveOrCreate 请求失败（内存流不该抛 IOException）", e);
        }
        return buffer.toByteArray();
    }

    @Override
    public Object[] decodeRequest(byte[] payload) {
        if (payload == null || payload.length == 0) {
            throw new IllegalArgumentException("account.resolveOrCreate 请求载荷为空");
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(payload))) {
            requireVersion(in);
            String platform = readString(in, AccountResolveRequest.MAX_PLATFORM_BYTES, "platform");
            int channelId = in.readInt();
            String thirdAccount = readString(in, AccountResolveRequest.MAX_THIRD_ACCOUNT_BYTES, "thirdAccount");
            requireNoTrailingBytes(in, "请求");
            return new Object[] {new AccountResolveRequest(platform, channelId, thirdAccount)};
        } catch (IOException e) {
            throw new IllegalArgumentException("account.resolveOrCreate 请求载荷被截断：" + e.getMessage(), e);
        }
    }

    @Override
    public byte[] encodeReply(Object result) {
        if (!(result instanceof AccountResolveReply reply)) {
            throw new IllegalArgumentException("resolveOrCreate 的返回值必须是 AccountResolveReply，实际："
                    + (result == null ? "null" : result.getClass().getName()));
        }
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(16);
        try (DataOutputStream out = new DataOutputStream(buffer)) {
            out.writeByte(VERSION);
            out.writeLong(reply.accountId());
            out.writeByte(reply.created() ? 1 : 0);
            out.writeByte(reply.hadAuth() ? 1 : 0);
            out.writeByte(reply.adult() ? 1 : 0);
        } catch (IOException e) {
            throw new IllegalStateException("编码 account.resolveOrCreate 应答失败（内存流不该抛 IOException）", e);
        }
        return buffer.toByteArray();
    }

    @Override
    public Object decodeReply(byte[] payload) {
        if (payload == null || payload.length == 0) {
            throw new IllegalArgumentException("account.resolveOrCreate 应答载荷为空");
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(payload))) {
            requireVersion(in);
            long accountId = in.readLong();
            boolean created = readBooleanByte(in, "created");
            boolean hadAuth = readBooleanByte(in, "hadAuth");
            boolean adult = readBooleanByte(in, "adult");
            requireNoTrailingBytes(in, "应答");
            return new AccountResolveReply(accountId, created, hadAuth, adult);
        } catch (IOException e) {
            throw new IllegalArgumentException("account.resolveOrCreate 应答载荷被截断：" + e.getMessage(), e);
        }
    }

    private static void requireVersion(DataInputStream in) throws IOException {
        int version = in.readUnsignedByte();
        if (version != VERSION) {
            throw new IllegalArgumentException("account.resolveOrCreate 载荷版本不支持：" + version
                    + "（本端是 " + VERSION + "；两端必须同时上线）");
        }
    }

    private static void writeString(DataOutputStream out, String value, int maxBytes, String field)
            throws IOException {
        String safe = value == null ? "" : value;
        byte[] bytes = safe.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > maxBytes) {
            throw new IllegalArgumentException(field + " 的 UTF-8 字节数超上限：" + bytes.length + " > " + maxBytes);
        }
        out.writeInt(bytes.length);
        out.write(bytes);
    }

    private static String readString(DataInputStream in, int maxBytes, String field) throws IOException {
        int length = in.readInt();
        if (length < 0 || length > maxBytes) {
            throw new IllegalArgumentException(field + " 的长度非法：" + length + "（上限 " + maxBytes
                    + "）；不校验就会让对端按一个伪造长度分配内存");
        }
        byte[] bytes = new byte[length];
        in.readFully(bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static boolean readBooleanByte(DataInputStream in, String field) throws IOException {
        int value = in.readUnsignedByte();
        if (value != 0 && value != 1) {
            throw new IllegalArgumentException(field + " 只能是 0/1，实际 " + value);
        }
        return value == 1;
    }

    private static void requireNoTrailingBytes(DataInputStream in, String what) throws IOException {
        if (in.available() > 0) {
            throw new IllegalArgumentException("account.resolveOrCreate " + what + "载荷尾部还有 "
                    + in.available() + " 字节未消费（两端版本不一致？）");
        }
    }
}
