package com.zyd.game.rpc.settlement;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * 结算 RPC 共用的长度前缀字符串与边界校验。
 *
 * <p>与 {@code usermail.MailWire} / {@code match.MatchWire} 同形，但单独一份：
 * 那两份是包内可见，且各自的字段上限随自己的协议演化，共用会让改一处上限时悄悄改掉另一处的协议。
 *
 * <p><b>读侧先比上限再分配</b>：长度前缀是攻击面，一个伪造的超大长度会让对端直接 OOM。
 */
final class SettlementWire {

    static final int MAX_ROUND_ID_BYTES = 128;
    static final int MAX_ROOM_ID_BYTES = 64;
    static final int MAX_ROOM_TYPE_BYTES = 64;
    static final int MAX_SUMMARY_BYTES = 1_024;
    static final int MAX_DETAIL_BYTES = 16_384;
    static final int MAX_REASON_BYTES = 32;

    private SettlementWire() {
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

    /** 写一段原始字节（带长度前缀与上限）。 */
    static void writeBytes(DataOutputStream out, byte[] value, int maxBytes, String field) throws IOException {
        byte[] bytes = value == null ? new byte[0] : value;
        if (bytes.length > maxBytes) {
            throw new IllegalArgumentException(field + " 的字节数超上限：" + bytes.length + " > " + maxBytes);
        }
        out.writeInt(bytes.length);
        out.write(bytes);
    }

    /** 读一段原始字节（先比上限再分配）。 */
    static byte[] readBytes(DataInputStream in, int maxBytes, String field) throws IOException {
        int length = in.readInt();
        if (length < 0 || length > maxBytes) {
            throw new IllegalArgumentException(field + " 的长度非法：" + length + "（上限 " + maxBytes + "）");
        }
        byte[] bytes = new byte[length];
        in.readFully(bytes);
        return bytes;
    }

    static void requireNoTrailingBytes(DataInputStream in) throws IOException {
        if (in.available() > 0) {
            throw new IllegalArgumentException("结算载荷尾部还有 " + in.available() + " 字节未消费（版本不一致？）");
        }
    }
}
