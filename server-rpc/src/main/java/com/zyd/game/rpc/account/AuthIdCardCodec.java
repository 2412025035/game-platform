package com.zyd.game.rpc.account;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

import com.zyd.game.rpc.peer.contract.PeerMethodCodec;

/**
 * {@link AuthIdCardContract#authIdCard} 的手写二进制编解码。
 *
 * <h2>线格式（版本 1）</h2>
 * <pre>
 * 请求： [byte version=1][long accountId][int nameLen][name UTF-8][int idCardLen][idCard UTF-8]
 * 应答： [byte version=1][int outcomeWireId][byte adult]
 * </pre>
 *
 * <p><b>长度先校验再分配</b>：姓名与身份证是外部输入，不校验长度前缀就能被一个
 * 伪造的大数字撑爆内存。
 *
 * <p><b>不打印内容</b>：本类的异常消息只带字段名与长度，绝不带姓名或身份证号。
 *
 * <p><b>并发</b>：无状态，可共享。
 */
public final class AuthIdCardCodec implements PeerMethodCodec {

    /** 线格式版本；改字段必须 +1，且两端同时上线。 */
    public static final byte VERSION = 1;

    @Override
    public byte[] encodeRequest(Object[] arguments) {
        if (arguments == null || arguments.length != 1 || !(arguments[0] instanceof AuthIdCardRequest request)) {
            throw new IllegalArgumentException("authIdCard 只接受一个 AuthIdCardRequest 参数，实际："
                    + (arguments == null ? "null" : arguments.length + " 个参数"));
        }
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(64);
        try (DataOutputStream out = new DataOutputStream(buffer)) {
            out.writeByte(VERSION);
            out.writeLong(request.accountId());
            writeString(out, request.name(), AuthIdCardRequest.MAX_NAME_BYTES, "name");
            writeString(out, request.idCard(), AuthIdCardRequest.MAX_ID_CARD_BYTES, "idCard");
        } catch (IOException e) {
            throw new IllegalStateException("编码 account.authIdCard 请求失败（内存流不该抛 IOException）", e);
        }
        return buffer.toByteArray();
    }

    @Override
    public Object[] decodeRequest(byte[] payload) {
        if (payload == null || payload.length == 0) {
            throw new IllegalArgumentException("account.authIdCard 请求载荷为空");
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(payload))) {
            requireVersion(in);
            long accountId = in.readLong();
            String name = readString(in, AuthIdCardRequest.MAX_NAME_BYTES, "name");
            String idCard = readString(in, AuthIdCardRequest.MAX_ID_CARD_BYTES, "idCard");
            requireNoTrailingBytes(in, "请求");
            return new Object[] {new AuthIdCardRequest(accountId, name, idCard)};
        } catch (IOException e) {
            throw new IllegalArgumentException("account.authIdCard 请求载荷被截断：" + e.getMessage(), e);
        }
    }

    @Override
    public byte[] encodeReply(Object result) {
        if (!(result instanceof AuthIdCardReply reply)) {
            throw new IllegalArgumentException("authIdCard 的返回值必须是 AuthIdCardReply，实际："
                    + (result == null ? "null" : result.getClass().getName()));
        }
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(8);
        try (DataOutputStream out = new DataOutputStream(buffer)) {
            out.writeByte(VERSION);
            out.writeInt(reply.outcome().wireId());
            out.writeByte(reply.adult() ? 1 : 0);
        } catch (IOException e) {
            throw new IllegalStateException("编码 account.authIdCard 应答失败（内存流不该抛 IOException）", e);
        }
        return buffer.toByteArray();
    }

    @Override
    public Object decodeReply(byte[] payload) {
        if (payload == null || payload.length == 0) {
            throw new IllegalArgumentException("account.authIdCard 应答载荷为空");
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(payload))) {
            requireVersion(in);
            AuthIdCardOutcome outcome = AuthIdCardOutcome.fromWireId(in.readInt());
            int adult = in.readUnsignedByte();
            if (adult != 0 && adult != 1) {
                throw new IllegalArgumentException("adult 只能是 0/1，实际 " + adult);
            }
            requireNoTrailingBytes(in, "应答");
            return new AuthIdCardReply(outcome, adult == 1);
        } catch (IOException e) {
            throw new IllegalArgumentException("account.authIdCard 应答载荷被截断：" + e.getMessage(), e);
        }
    }

    private static void requireVersion(DataInputStream in) throws IOException {
        int version = in.readUnsignedByte();
        if (version != VERSION) {
            throw new IllegalArgumentException("account.authIdCard 载荷版本不支持：" + version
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

    private static void requireNoTrailingBytes(DataInputStream in, String what) throws IOException {
        if (in.available() > 0) {
            throw new IllegalArgumentException("account.authIdCard " + what + "载荷尾部还有 "
                    + in.available() + " 字节未消费（两端版本不一致？）");
        }
    }
}
