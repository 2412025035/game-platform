package com.zyd.game.gameserver.ops;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/**
 * 极简 PB（无序号）帧客户端：只做「发一条测试登录 + 读一条响应」。
 *
 * <p><b>为什么手写 protobuf 编解码</b>：登录消息类（{@code TestLoginRequest}）
 * 需要由 {@code protoc} 从 {@code proto/} 生成，而 game-platform 侧目前没有这条生成链
 * （见 {@code archive/module-docs/mainserver/integration-environment.md} §6.7）。字段只有三个，手写线格式比引入构建步骤便宜。
 *
 * <p><b>线格式</b>（外部引擎的约定，来自它的 {@code TcpInboundHandler} 与无序号请求封装类）：<pre>
 *   [int32 byteNum][byte type=2][byte cmdLen][cmd][protobuf bytes]
 * </pre>
 * {@code byteNum} 是「类型 + 负载」的字节数；cmd 用 1 字节长度前缀 + UTF-8。
 *
 * <p><b>并发</b>：无状态工具类，每次调用建一条独立连接。
 */
final class LoginClient {

    /** 外部引擎的消息类型：扩展消息（无序号）。 */
    static final int TYPE_EXTENSION_WITHOUT_SEQ = 2;

    /** 一条登录响应的结果（只取本工程关心的字段）。 */
    static final class LoginResult {
        final int resultConst;
        final String resultMsg;
        final long userId;

        LoginResult(int resultConst, String resultMsg, long userId) {
            this.resultConst = resultConst;
            this.resultMsg = resultMsg;
            this.userId = userId;
        }

        boolean success() {
            return resultConst == 1;
        }

        @Override
        public String toString() {
            return "resultConst=" + resultConst + " resultMsg=" + resultMsg + " userId=" + userId;
        }
    }

    private LoginClient() {
    }

    /**
     * 发一条 {@code 0_0}（测试登录）并等待响应。
     *
     * @param port 服务端端口
     * @param keepOpen 返回前是否保持连接（生命周期探针要复用同一条连接做「断线」）
     */
    static LoginResult loginTest(Socket socket, String account, int zoneId) throws Exception {
        byte[] cmd = "0_0".getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        writeString(body, 1, account);      // TestLoginRequest.account
        writeVarintField(body, 2, zoneId);  // TestLoginRequest.zoneId
        writeString(body, 3, "probe-1.0");  // TestLoginRequest.clientVersion
        byte[] payload = body.toByteArray();

        DataOutputStream out = new DataOutputStream(socket.getOutputStream());
        out.writeInt(1 + 1 + cmd.length + payload.length);
        out.writeByte(TYPE_EXTENSION_WITHOUT_SEQ);
        out.writeByte(cmd.length);
        out.write(cmd);
        out.write(payload);
        out.flush();

        return readResponse(socket);
    }

    static Socket connect(int port) throws Exception {
        Socket socket = new Socket(InetAddress.getLoopbackAddress(), port);
        socket.setSoTimeout(20_000);
        return socket;
    }

    /**
     * 读登录响应帧。
     *
     * <p><b>为什么按命令字过滤</b>：登录连接上服务端可能先推一帧其它消息（会话注册 / 通知），
     * 旧实现「读第一帧就当响应」—— 用其它消息的载荷去解 {@code TestLoginResponse}，
     * 表现是随机的 {@code StringIndexOutOfBoundsException}（实测 5 次里出现 2 次）。
     * 这里循环读到 {@code cmd=0_0} 为止，其它帧打一行 {@code LOGIN_SKIP_FRAME} 后跳过。
     *
     * <p><b>越界即报错并打帧内容</b>：字段长度超过剩余字节时不再让 {@code String} 构造器抛
     * 一个看不出上下文的异常，而是抛出带 {@code byteNum / cmd / 十六进制载荷} 的
     * {@link IllegalStateException} —— 下次再出现就能直接看出是哪一帧不对。
     */
    private static LoginResult readResponse(Socket socket) throws Exception {
        DataInputStream in = new DataInputStream(socket.getInputStream());
        while (true) {
            int byteNum = in.readInt();
            int type = in.readUnsignedByte();
            int cmdLen = in.readUnsignedByte();
            byte[] cmdBytes = new byte[cmdLen];
            in.readFully(cmdBytes);
            String cmd = new String(cmdBytes, StandardCharsets.UTF_8);
            int payloadLen = byteNum - 2 - cmdLen;
            if (payloadLen < 0) {
                throw new IllegalStateException("帧长度非法：byteNum=" + byteNum + " cmdLen=" + cmdLen
                        + " cmd=" + cmd);
            }
            byte[] pb = new byte[payloadLen];
            in.readFully(pb);
            if (!"0_0".equals(cmd)) {
                System.out.println("LOGIN_SKIP_FRAME type=" + type + " cmd=" + cmd
                        + " payload=" + hex(pb, 32));
                continue;
            }
            return parseLoginResponse(pb, byteNum, cmd);
        }
    }

    /** 解析 {@code TestLoginResponse}：只取 {@code resultConst(1)} / {@code resultMsg(2)} / {@code userId(11)}。 */
    private static LoginResult parseLoginResponse(byte[] pb, int byteNum, String cmd) {
        int resultConst = -1;
        String resultMsg = "";
        long userId = 0L;
        Cursor cursor = new Cursor(pb);
        while (cursor.hasMore()) {
            long tag = cursor.readVarint();
            int fieldNo = (int) (tag >>> 3);
            int wireType = (int) (tag & 0x7);
            if (wireType == 0) {
                long v = cursor.readVarint();
                if (fieldNo == 1) {
                    resultConst = (int) v;
                } else if (fieldNo == 11) {
                    userId = v;
                }
            } else if (wireType == 2) {
                int len = (int) cursor.readVarint();
                if (len < 0 || cursor.remaining() < len) {
                    throw badFrame("字段长度超过剩余字节（len=" + len + " 剩余=" + cursor.remaining() + "）",
                            pb, byteNum, cmd, fieldNo);
                }
                if (fieldNo == 2) {
                    resultMsg = new String(pb, cursor.position(), len, StandardCharsets.UTF_8);
                }
                cursor.skip(len);
            } else {
                break; // 只关心 varint 与长度前缀两种线型
            }
        }
        return new LoginResult(resultConst, resultMsg, userId);
    }

    /**
     * 载荷上的游标：<b>tag 也必须按 varint 读</b>。
     *
     * <p>旧实现把 tag 当单字节（{@code pb[i++] & 0xFF}），于是字段号 ≥ 16 的 tag（两字节）会被
     * 拆成「tag + 长度」，从那里开始整帧错位 —— 表现是随机的
     * {@code StringIndexOutOfBoundsException}（实测 3 次里 1–2 次，取决于响应里有没有
     * field 20/21/22/24）。本类按 protobuf 线格式逐字节读，错位不会发生。
     */
    private static final class Cursor {

        private final byte[] payload;

        private int index;

        private Cursor(byte[] payload) {
            this.payload = payload;
        }

        private boolean hasMore() {
            return index < payload.length;
        }

        private int position() {
            return index;
        }

        private int remaining() {
            return payload.length - index;
        }

        private void skip(int count) {
            index += count;
        }

        private long readVarint() {
            long value = 0L;
            int shift = 0;
            while (true) {
                if (index >= payload.length) {
                    throw new IllegalStateException("varint 越界：payload 长度=" + payload.length);
                }
                int b = payload[index++] & 0xFF;
                value |= (long) (b & 0x7F) << shift;
                if ((b & 0x80) == 0) {
                    return value;
                }
                shift += 7;
                if (shift >= 64) {
                    throw new IllegalStateException("varint 过长（超过 64 位）：payload 长度=" + payload.length);
                }
            }
        }
    }

    private static IllegalStateException badFrame(String what, byte[] payload, int byteNum, String cmd,
                                                  int fieldNo) {
        return new IllegalStateException("登录响应解析失败：" + what + "；byteNum=" + byteNum
                + " cmd=" + cmd + " field=" + fieldNo + " payload=" + hex(payload, 64));
    }

    private static String hex(byte[] bytes, int limit) {
        StringBuilder sb = new StringBuilder();
        int count = Math.min(bytes.length, limit);
        for (int i = 0; i < count; i++) {
            sb.append(String.format("%02X", bytes[i]));
        }
        if (bytes.length > count) {
            sb.append("..(").append(bytes.length).append(" bytes)");
        }
        return sb.toString();
    }

    private static void writeString(ByteArrayOutputStream out, int fieldNo, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        out.write((fieldNo << 3) | 2);
        writeVarint(out, bytes.length);
        out.write(bytes, 0, bytes.length);
    }

    private static void writeVarintField(ByteArrayOutputStream out, int fieldNo, long value) {
        out.write(fieldNo << 3);
        writeVarint(out, value);
    }

    private static void writeVarint(ByteArrayOutputStream out, long value) {
        while (true) {
            if ((value & ~0x7FL) == 0) {
                out.write((int) value);
                return;
            }
            out.write((int) ((value & 0x7F) | 0x80));
            value >>>= 7;
        }
    }
}
