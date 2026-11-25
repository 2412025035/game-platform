package com.zyd.game.rpc.usercall;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

import com.zyd.game.rpc.peer.contract.PeerMethodCodec;

/**
 * {@link UserCallContract#kickOut} 的<b>手写二进制编解码</b>（线格式就是这段代码）。
 *
 * <h2>线格式（版本 1）</h2>
 * <pre>
 * 请求： [byte version=1][long userId][int promptLen][prompt UTF-8][int requestIdLen][requestId UTF-8]
 * 响应： [byte version=1][byte kicked(1/0)][int reasonLen][reason UTF-8]
 * </pre>
 *
 * <h2>为什么手写而不是用 protobuf</h2>
 * 两个字段的载荷不值得为它维护一份 {@code .proto} 与描述符池（那套成本是给「多语言/多版本兼容」
 * 付的，这里只对内）。手写的代价是「改字段必须改版本号」，所以 {@link #VERSION} 只增不改。
 *
 * <h2>解码必须先校验长度</h2>
 * 长度前缀是<b>攻击面</b>：不校验就 {@code new byte[len]}，一个 4 字节的 {@code 0x7fffffff}
 * 就能让对端分配 2GB 并在分配失败时抛 {@code OutOfMemoryError}（那不在异常处理范围内）。
 * 本类对每段都先比上限再读，并且读完要求<b>没有剩余字节</b>（多余字节说明两端版本不一致）。
 *
 * <p><b>并发</b>：无状态，可共享（每次调用只读字段、只用局部变量）。
 */
public final class KickOutCodec implements PeerMethodCodec {

    /** 线格式版本；改字段必须 +1，且两端同时上线。 */
    public static final byte VERSION = 1;

    /** {@code prompt} 的 UTF-8 字节上限（200 字符 × 最多 4 字节，留余量）。 */
    private static final int MAX_PROMPT_BYTES = 1024;

    /** {@code requestId} 的 UTF-8 字节上限。 */
    private static final int MAX_REQUEST_ID_BYTES = 256;

    /** {@code reason} 的 UTF-8 字节上限。 */
    private static final int MAX_REASON_BYTES = 256;

    @Override
    public byte[] encodeRequest(Object[] arguments) {
        if (arguments == null || arguments.length != 1 || !(arguments[0] instanceof KickOutRequest request)) {
            throw new IllegalArgumentException("kickOut 只接受一个 KickOutRequest 参数，实际："
                    + (arguments == null ? "null" : arguments.length + " 个参数"));
        }
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(96);
        try (DataOutputStream out = new DataOutputStream(buffer)) {
            out.writeByte(VERSION);
            out.writeLong(request.userId());
            writeString(out, request.prompt(), MAX_PROMPT_BYTES, "prompt");
            writeString(out, request.requestId(), MAX_REQUEST_ID_BYTES, "requestId");
        } catch (IOException e) {
            throw new IllegalStateException("编码 kickOut 请求失败（内存流不该抛 IOException）", e);
        }
        return buffer.toByteArray();
    }

    @Override
    public Object[] decodeRequest(byte[] payload) {
        if (payload == null || payload.length == 0) {
            throw new IllegalArgumentException("kickOut 请求载荷为空");
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(payload))) {
            requireVersion(in);
            long userId = in.readLong();
            String prompt = readString(in, MAX_PROMPT_BYTES, "prompt");
            String requestId = readString(in, MAX_REQUEST_ID_BYTES, "requestId");
            requireNoTrailingBytes(in);
            return new Object[] {new KickOutRequest(userId, prompt, requestId)};
        } catch (IOException e) {
            throw new IllegalArgumentException("kickOut 请求载荷被截断：" + e.getMessage(), e);
        }
    }

    @Override
    public byte[] encodeReply(Object result) {
        if (!(result instanceof KickOutReply reply)) {
            throw new IllegalArgumentException("kickOut 的返回值必须是 KickOutReply，实际："
                    + (result == null ? "null" : result.getClass().getName()));
        }
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(48);
        try (DataOutputStream out = new DataOutputStream(buffer)) {
            out.writeByte(VERSION);
            out.writeByte(reply.kicked() ? 1 : 0);
            writeString(out, reply.reason(), MAX_REASON_BYTES, "reason");
        } catch (IOException e) {
            throw new IllegalStateException("编码 kickOut 响应失败（内存流不该抛 IOException）", e);
        }
        return buffer.toByteArray();
    }

    @Override
    public Object decodeReply(byte[] payload) {
        if (payload == null || payload.length == 0) {
            throw new IllegalArgumentException("kickOut 响应载荷为空");
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(payload))) {
            requireVersion(in);
            int kicked = in.readUnsignedByte();
            if (kicked != 0 && kicked != 1) {
                throw new IllegalArgumentException("kickOut 响应的 kicked 只能是 0/1，实际：" + kicked);
            }
            String reason = readString(in, MAX_REASON_BYTES, "reason");
            requireNoTrailingBytes(in);
            return new KickOutReply(kicked == 1, reason);
        } catch (IOException e) {
            throw new IllegalArgumentException("kickOut 响应载荷被截断：" + e.getMessage(), e);
        }
    }

    private static void requireVersion(DataInputStream in) throws IOException {
        int version = in.readUnsignedByte();
        if (version != VERSION) {
            throw new IllegalArgumentException("kickOut 载荷版本不支持：" + version + "（本端是 " + VERSION
                    + "；两端必须同时上线）");
        }
    }

    private static void writeString(DataOutputStream out, String value, int maxBytes, String field)
            throws IOException {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > maxBytes) {
            throw new IllegalArgumentException(field + " 的 UTF-8 字节数超上限：" + bytes.length
                    + " > " + maxBytes);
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

    private static void requireNoTrailingBytes(DataInputStream in) throws IOException {
        if (in.available() > 0) {
            throw new IllegalArgumentException("kickOut 载荷尾部还有 " + in.available()
                    + " 字节未消费（两端版本不一致？）");
        }
    }
}
