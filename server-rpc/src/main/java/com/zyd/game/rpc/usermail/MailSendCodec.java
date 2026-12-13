package com.zyd.game.rpc.usermail;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;

import com.zyd.game.rpc.peer.contract.PeerMethodCodec;

/**
 * GM 直发邮件 v1：
 * 请求 [byte 1][str requestKey][long userId][str operator][str reason][str mailType]
 *       [str title][str body][str attachments][long expireAtMs]
 * 响应 [byte 1][byte delivered][long mailId][str reason][str message]。
 */
public final class MailSendCodec implements PeerMethodCodec {

    public static final byte VERSION = 1;

    @Override
    public byte[] encodeRequest(Object[] arguments) {
        if (arguments == null || arguments.length != 1 || !(arguments[0] instanceof MailSendRequest request)) {
            throw new IllegalArgumentException("send 只接受一个 MailSendRequest");
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(256);
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeByte(VERSION);
            MailWire.writeString(out, request.requestKey(), MailWire.MAX_COMMAND_ID_BYTES, "requestKey");
            out.writeLong(request.userId());
            MailWire.writeString(out, request.operator(), MailWire.MAX_OPERATOR_BYTES, "operator");
            MailWire.writeString(out, request.reason(), MailWire.MAX_REASON_BYTES, "reason");
            MailWire.writeString(out, request.mailType(), MailWire.MAX_MAIL_TYPE_BYTES, "mailType");
            MailWire.writeString(out, request.title(), MailWire.MAX_TITLE_BYTES, "title");
            MailWire.writeString(out, request.body(), MailWire.MAX_BODY_BYTES, "body");
            MailWire.writeString(out, request.attachments(), MailWire.MAX_ATTACHMENTS_BYTES, "attachments");
            out.writeLong(request.expireAtMs());
        } catch (IOException e) {
            throw new IllegalStateException("编码 GM 邮件请求失败", e);
        }
        return bytes.toByteArray();
    }

    @Override
    public Object[] decodeRequest(byte[] payload) {
        if (payload == null || payload.length == 0) {
            throw new IllegalArgumentException("GM 邮件请求为空");
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(payload))) {
            requireVersion(in);
            String requestKey = MailWire.readString(in, MailWire.MAX_COMMAND_ID_BYTES, "requestKey");
            long userId = in.readLong();
            String operator = MailWire.readString(in, MailWire.MAX_OPERATOR_BYTES, "operator");
            String reason = MailWire.readString(in, MailWire.MAX_REASON_BYTES, "reason");
            String mailType = MailWire.readString(in, MailWire.MAX_MAIL_TYPE_BYTES, "mailType");
            String title = MailWire.readString(in, MailWire.MAX_TITLE_BYTES, "title");
            String body = MailWire.readString(in, MailWire.MAX_BODY_BYTES, "body");
            String attachments = MailWire.readString(in, MailWire.MAX_ATTACHMENTS_BYTES, "attachments");
            long expireAtMs = in.readLong();
            MailWire.requireNoTrailingBytes(in);
            return new Object[] {new MailSendRequest(requestKey, userId, operator, reason, mailType,
                    title, body, attachments, expireAtMs)};
        } catch (IOException e) {
            throw new IllegalArgumentException("GM 邮件请求被截断：" + e.getMessage(), e);
        }
    }

    @Override
    public byte[] encodeReply(Object result) {
        if (!(result instanceof MailSendReply reply)) {
            throw new IllegalArgumentException("send 返回值必须是 MailSendReply");
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(128);
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeByte(VERSION);
            out.writeByte(reply.delivered() ? 1 : 0);
            out.writeLong(reply.mailId());
            MailWire.writeString(out, reply.reason(), MailWire.MAX_REASON_BYTES, "reason");
            MailWire.writeString(out, reply.message(), MailWire.MAX_BODY_BYTES, "message");
        } catch (IOException e) {
            throw new IllegalStateException("编码 GM 邮件响应失败", e);
        }
        return bytes.toByteArray();
    }

    @Override
    public Object decodeReply(byte[] payload) {
        if (payload == null || payload.length == 0) {
            throw new IllegalArgumentException("GM 邮件响应为空");
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(payload))) {
            requireVersion(in);
            int delivered = in.readUnsignedByte();
            if (delivered != 0 && delivered != 1) {
                throw new IllegalArgumentException("delivered 只能是 0/1：" + delivered);
            }
            long mailId = in.readLong();
            String reason = MailWire.readString(in, MailWire.MAX_REASON_BYTES, "reason");
            String message = MailWire.readString(in, MailWire.MAX_BODY_BYTES, "message");
            MailWire.requireNoTrailingBytes(in);
            return new MailSendReply(delivered == 1, mailId, reason, message);
        } catch (IOException e) {
            throw new IllegalArgumentException("GM 邮件响应被截断：" + e.getMessage(), e);
        }
    }

    private static void requireVersion(DataInputStream in) throws IOException {
        int version = in.readUnsignedByte();
        if (version != VERSION) {
            throw new IllegalArgumentException("GM 邮件载荷版本不支持：" + version + "（本端 " + VERSION + "）");
        }
    }
}
