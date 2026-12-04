package com.zyd.game.gameserver.ops;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/**
 * 手写的 admin（GM）客户端：发一条命令、读一条应答。
 *
 * <p><b>为什么两个探针共用一个类</b>：自有引擎探针（{@code OwnEngineLoginProbe --flow=admin}）与
 * 外部引擎侧的 admin 探针都要发同一种帧。各写一份的代价不是代码量，而是
 * <b>两份帧格式会漂移</b> —— 一处少写一个长度前缀，现象是「服务端不回包」，而两边日志都正常。
 *
 * <p><b>帧格式是反编译核对出来的，不是猜的</b>：
 * <ul>
 *   <li>请求体（{@code AdminRequest_PB} 与外部的 {@code AdminPBRequest_FromPB} 逐行相同）：
 *       {@code [1 字节长度][user][1 字节长度][password][2 字节长度][cmd][4 字节参数个数]} +
 *       每个参数 {@code [4 字节长度][参数]}；</li>
 *   <li>帧头：{@code [4 字节总长][1 字节类型]}，总长<b>含</b>类型字节、<b>不含</b>那 4 字节长度本身，
 *       类型是 {@code ADMIN=1}；</li>
 *   <li>应答体（{@code AdminResponse} 与 {@code AdminPBResponse_ToPB} 逐行相同）：
 *       {@code [4 字节结果码][4 字节长度][描述]}。</li>
 * </ul>
 *
 * <p><b>为什么手写而不生成</b>：admin 请求不是 protobuf 消息（是「长度前缀字段」的自定义格式），
 * 没有 {@code .proto} 可生成；而这两个探针只需要「发一条、读一条」。
 *
 * <p><b>并发</b>：无状态；每次调用用调用方给的 socket，不做缓冲（一条命令一条应答）。
 */
final class AdminClient {

    /** 消息类型：{@code MessageTypes.ADMIN}。 */
    static final byte TYPE_ADMIN = 1;

    private AdminClient() {
    }

    /** 一条 admin 应答。 */
    static final class Response {
        final int type;
        final int resultCode;
        final String description;

        Response(int type, int resultCode, String description) {
            this.type = type;
            this.resultCode = resultCode;
            this.description = description;
        }

        /** 一行摘要（描述里的换行折成 {@code |}，太长截断）—— 给探针打印用。 */
        String describe() {
            String oneLine = description == null ? "null" : description.replace('\n', '|');
            if (oneLine.length() > 200) {
                oneLine = oneLine.substring(0, 200) + "...";
            }
            return "type=" + type + " resultCode=" + resultCode + " desc=" + oneLine;
        }
    }

    /** 发一条 admin 请求。 */
    static void send(Socket socket, String user, String password, String cmd, String[] cmdArgs)
            throws IOException {
        java.io.ByteArrayOutputStream head = new java.io.ByteArrayOutputStream();
        writePrefixedString(head, 1, user);
        writePrefixedString(head, 1, password);
        writePrefixedString(head, 2, cmd);
        byte[] headBytes = head.toByteArray();
        int argsBytes = 4;
        for (String arg : cmdArgs) {
            argsBytes += 4 + arg.getBytes(StandardCharsets.UTF_8).length;
        }
        DataOutputStream out = new DataOutputStream(socket.getOutputStream());
        out.writeInt(1 + headBytes.length + argsBytes);
        out.writeByte(TYPE_ADMIN);
        out.write(headBytes);
        out.writeInt(cmdArgs.length);
        for (String arg : cmdArgs) {
            byte[] bytes = arg.getBytes(StandardCharsets.UTF_8);
            out.writeInt(bytes.length);
            out.write(bytes);
        }
        out.flush();
    }

    /**
     * 读一条 admin 应答。
     *
     * @throws IOException 长度对不上时抛（说明帧布局变了或读错了类型，继续读只会读到垃圾）
     */
    static Response read(Socket socket) throws IOException {
        DataInputStream in = new DataInputStream(socket.getInputStream());
        int byteNum = in.readInt();
        int type = in.readUnsignedByte();
        int resultCode = in.readInt();
        int descLength = in.readInt();
        byte[] desc = new byte[descLength];
        in.readFully(desc);
        int consumed = 1 + 4 + 4 + descLength;
        if (consumed != byteNum) {
            throw new IOException("admin 应答长度不符：byteNum=" + byteNum + " 实际消费=" + consumed
                    + "（帧布局见 AdminClient 的类注释）");
        }
        return new Response(type, resultCode, new String(desc, StandardCharsets.UTF_8));
    }

    /** 从 {@code key:value} 行里取整数；取不到返回 -1（便于判据统一处理）。 */
    static int parseCount(String body, String key) {        if (body == null) {
            return -1;
        }
        for (String line : body.split("\n")) {
            String trimmed = line.trim();
            if (trimmed.startsWith(key + ":")) {
                String value = trimmed.substring(key.length() + 1).trim();
                int end = 0;
                while (end < value.length() && (Character.isDigit(value.charAt(end)) || value.charAt(end) == '-')) {
                    end++;
                }
                try {
                    return Integer.parseInt(value.substring(0, end));
                } catch (NumberFormatException e) {
                    return -1;
                }
            }
        }
        return -1;
    }

    /**
     * 从 {@code key=value} 形式的正文里取整数；取不到返回 {@code -1}。
     *
     * <p><b>为什么不复用 {@link #parseCount}</b>：那个按行找 {@code key:} 前缀（{@code print_info}
     * 的正文是多行 {@code key:value}），而重载报告是一行 {@code handlers=4 failures=0}
     * （见 {@code ResourceReloadReport#summary()}）。混用会静默取不到 —— 探针把 {@code -1}
     * 当失败处理，所以不会假绿，但会把「格式不同」误报成「字段缺失」。
     */
    static int parseIntValue(String body, String key) {
        if (body == null) {
            return -1;
        }
        String needle = key + "=";
        int at = body.indexOf(needle);
        if (at < 0) {
            return -1;
        }
        int i = at + needle.length();
        int end = i;
        while (end < body.length() && (Character.isDigit(body.charAt(end)) || body.charAt(end) == '-')) {
            end++;
        }
        try {
            return Integer.parseInt(body.substring(i, end));
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static void writePrefixedString(java.io.ByteArrayOutputStream out, int prefixLength, String value)
            throws IOException {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        if (prefixLength == 1) {
            out.write(bytes.length);
        } else {
            out.write((bytes.length >>> 8) & 0xFF);
            out.write(bytes.length & 0xFF);
        }
        out.write(bytes);
    }
}
