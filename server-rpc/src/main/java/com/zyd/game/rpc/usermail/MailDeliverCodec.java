package com.zyd.game.rpc.usermail;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

import com.zyd.game.rpc.peer.contract.PeerMethodCodec;

/**
 * {@link MailDeliverContract#deliver} 的<b>手写二进制编解码</b>（线格式就是这段代码）。
 *
 * <h2>线格式（版本 1）</h2>
 * <pre>
 * 请求： [byte ver=1][long userId][str sourceCommandId][str mailType][str title][str body]
 *        [str attachments][long expireAtMs]        （str = int 长度 + UTF-8 字节）
 * 响应： [byte ver=1][byte delivered][long mailId][str reason]
 * </pre>
 *
 * <p><b>每一段都先比上限再分配</b>：长度前缀是攻击面 —— 不校验就 {@code new byte[len]}，
 * 一个伪造的 {@code 0x7fffffff} 能让对端分配 2GB（{@code OutOfMemoryError} 不在异常处理范围内）。
 * 解码还要求<b>没有剩余字节</b>：多余字节说明两端版本不一致，静默忽略会让新字段永远读成默认值。
 *
 * <p><b>并发</b>：无状态，可共享。
 */
public final class MailDeliverCodec implements PeerMethodCodec {

    /** 线格式版本；改字段必须 +1，且两端同时上线。 */
    public static final byte VERSION = 1;

    static final int MAX_COMMAND_ID_BYTES = 256;

    static final int MAX_MAIL_TYPE_BYTES = 32;

    /** 与 DDL 的 {@code VARCHAR(64)} 对齐（UTF-8 最多 4 字节/字符）。 */
    static final int MAX_TITLE_BYTES = 512;

    /** 与 DDL 的 {@code VARCHAR(1024)} 对齐。 */
    static final int MAX_BODY_BYTES = 4_096;

    /** 附件是 TEXT（命令行工具与 GM 同款写法），给足余量但不无限。 */
    static final int MAX_ATTACHMENTS_BYTES = 16_384;

    static final int MAX_REASON_BYTES = 64;

    @Override
    public byte[] encodeRequest(Object[] arguments) {
        if (arguments == null || arguments.length != 1 || !(arguments[0] instanceof MailDeliverRequest request)) {
            throw new IllegalArgumentException("deliver 只接受一个 MailDeliverRequest 参数，实际："
                    + (arguments == null ? "null" : arguments.length + " 个参数"));
        }
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(256);
        try (DataOutputStream out = new DataOutputStream(buffer)) {
            out.writeByte(VERSION);
            out.writeLong(request.userId());
            writeString(out, request.sourceCommandId(), MAX_COMMAND_ID_BYTES, "sourceCommandId");
            writeString(out, request.mailType(), MAX_MAIL_TYPE_BYTES, "mailType");
            writeString(out, request.title(), MAX_TITLE_BYTES, "title");
            writeString(out, request.body(), MAX_BODY_BYTES, "body");
            writeString(out, request.attachments(), MAX_ATTACHMENTS_BYTES, "attachments");
            out.writeLong(request.expireAtMs());
        } catch (IOException e) {
            throw new IllegalStateException("编码邮件投递请求失败（内存流不该抛 IOException）", e);
        }
        return buffer.toByteArray();
    }

    @Override
    public Object[] decodeRequest(byte[] payload) {
        if (payload == null || payload.length == 0) {
            throw new IllegalArgumentException("邮件投递请求载荷为空");
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(payload))) {
            requireVersion(in);
            long userId = in.readLong();
            String sourceCommandId = readString(in, MAX_COMMAND_ID_BYTES, "sourceCommandId");
            String mailType = readString(in, MAX_MAIL_TYPE_BYTES, "mailType");
            String title = readString(in, MAX_TITLE_BYTES, "title");
            String body = readString(in, MAX_BODY_BYTES, "body");
            String attachments = readString(in, MAX_ATTACHMENTS_BYTES, "attachments");
            long expireAtMs = in.readLong();
            requireNoTrailingBytes(in);
            return new Object[] {new MailDeliverRequest(userId, sourceCommandId, mailType, title, body,
                    attachments, expireAtMs)};
        } catch (IOException e) {
            throw new IllegalArgumentException("邮件投递请求载荷被截断：" + e.getMessage(), e);
        }
    }

    @Override
    public byte[] encodeReply(Object result) {
        if (!(result instanceof MailDeliverReply reply)) {
            throw new IllegalArgumentException("deliver 的返回值必须是 MailDeliverReply，实际："
                    + (result == null ? "null" : result.getClass().getName()));
        }
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(64);
        try (DataOutputStream out = new DataOutputStream(buffer)) {
            out.writeByte(VERSION);
            out.writeByte(reply.delivered() ? 1 : 0);
            out.writeLong(reply.mailId());
            writeString(out, reply.reason(), MAX_REASON_BYTES, "reason");
        } catch (IOException e) {
            throw new IllegalStateException("编码邮件投递响应失败（内存流不该抛 IOException）", e);
        }
        return buffer.toByteArray();
    }

    @Override
    public Object decodeReply(byte[] payload) {
        if (payload == null || payload.length == 0) {
            throw new IllegalArgumentException("邮件投递响应载荷为空");
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(payload))) {
            requireVersion(in);
            int delivered = in.readUnsignedByte();
            if (delivered != 0 && delivered != 1) {
                throw new IllegalArgumentException("邮件投递响应的 delivered 只能是 0/1，实际：" + delivered);
            }
            long mailId = in.readLong();
            String reason = readString(in, MAX_REASON_BYTES, "reason");
            requireNoTrailingBytes(in);
            return new MailDeliverReply(delivered == 1, mailId, reason);
        } catch (IOException e) {
            throw new IllegalArgumentException("邮件投递响应载荷被截断：" + e.getMessage(), e);
        }
    }

    private static void requireVersion(DataInputStream in) throws IOException {
        int version = in.readUnsignedByte();
        if (version != VERSION) {
            throw new IllegalArgumentException("邮件投递载荷版本不支持：" + version + "（本端是 " + VERSION
                    + "；两端必须同时上线）");
        }
    }

    private static void writeString(DataOutputStream out, String value, int maxBytes, String field)
            throws IOException {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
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

    private static void requireNoTrailingBytes(DataInputStream in) throws IOException {
        if (in.available() > 0) {
            throw new IllegalArgumentException("邮件投递载荷尾部还有 " + in.available()
                    + " 字节未消费（两端版本不一致？）");
        }
    }
}
