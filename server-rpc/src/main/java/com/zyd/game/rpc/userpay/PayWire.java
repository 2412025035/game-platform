package com.zyd.game.rpc.userpay;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * 支付 RPC 共用的长度前缀字符串与边界校验。
 *
 * <p>与 {@code usermail.MailWire} 同形：长度前缀是攻击面，读侧必须先比上限再分配。
 * 单独一份而不是复用 {@code MailWire}：后者是包内可见（{@code final class} 非 public），
 * 且邮件与支付的字段上限会各自演化，共用一份会让改邮件上限时悄悄改掉支付的协议。
 */
final class PayWire {

    static final int MAX_COMMAND_ID_BYTES = 64;
    static final int MAX_ORDER_ID_BYTES = 64;
    static final int MAX_PRODUCT_ID_BYTES = 64;
    static final int MAX_CHANNEL_BYTES = 32;
    static final int MAX_DELIVER_VIA_BYTES = 16;
    static final int MAX_ITEMS_TEXT_BYTES = 16_384;
    static final int MAX_DIGEST_BYTES = 64;
    static final int MAX_OUTCOME_BYTES = 16;
    static final int MAX_RESULT_CODE_BYTES = 32;
    static final int MAX_MESSAGE_BYTES = 512;

    private PayWire() {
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
            throw new IllegalArgumentException("支付载荷尾部还有 " + in.available() + " 字节未消费（版本不一致？）");
        }
    }
}
