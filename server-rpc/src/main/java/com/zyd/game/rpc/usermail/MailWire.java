package com.zyd.game.rpc.usermail;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/** 邮件 RPC 共用的长度前缀字符串与边界校验；不改变既有跨服契约的字段顺序。 */
final class MailWire {

    static final int MAX_COMMAND_ID_BYTES = 256;
    static final int MAX_MAIL_TYPE_BYTES = 32;
    static final int MAX_TITLE_BYTES = 512;
    static final int MAX_BODY_BYTES = 4_096;
    static final int MAX_ATTACHMENTS_BYTES = 16_384;
    static final int MAX_REASON_BYTES = 64;
    static final int MAX_OPERATOR_BYTES = 128;

    private MailWire() {
    }

    static void writeString(DataOutputStream out, String value, int maxBytes, String field) throws IOException {
        byte[] bytes = (value == null ? "" : value).getBytes(StandardCharsets.UTF_8);
        if (bytes.length > maxBytes) {
            throw new IllegalArgumentException(field + " 的 UTF-8 字节数超上限：" + bytes.length + " > " + maxBytes);
        }
        out.writeInt(bytes.length);
        out.write(bytes);
    }

    static String readString(DataInputStream in, int maxBytes, String field) throws IOException {
        int length = in.readInt();
        if (length < 0 || length > maxBytes) {
            throw new IllegalArgumentException(field + " 的长度非法：" + length + "（上限 " + maxBytes + "）");
        }
        byte[] bytes = new byte[length];
        in.readFully(bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    static void requireNoTrailingBytes(DataInputStream in) throws IOException {
        if (in.available() > 0) {
            throw new IllegalArgumentException("邮件载荷尾部还有 " + in.available() + " 字节未消费（版本不一致？）");
        }
    }
}
