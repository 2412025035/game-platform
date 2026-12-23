package com.zyd.game.rpc.match;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * 匹配 RPC 共用的长度前缀字符串与边界校验。
 *
 * <p>与 {@code userpay.PayWire} / {@code usermail.MailWire} 同形：长度前缀是攻击面，
 * 读侧必须先比上限再分配。单独一份而不是复用它们：那两份是包内可见，且字段上限
 * 各随自己的协议演化，共用一份会让改一处上限时悄悄改掉另一处的协议。
 */
final class MatchWire {

    static final int MAX_REQUEST_ID_BYTES = 64;
    static final int MAX_ROOM_TYPE_BYTES = 64;
    static final int MAX_REASON_BYTES = 32;

    private MatchWire() {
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
            throw new IllegalArgumentException("匹配载荷尾部还有 " + in.available() + " 字节未消费（版本不一致？）");
        }
    }
}
