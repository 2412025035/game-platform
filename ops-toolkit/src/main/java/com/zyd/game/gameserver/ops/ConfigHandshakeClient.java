package com.zyd.game.gameserver.ops;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.google.protobuf.DescriptorProtos.FileDescriptorSet;
import com.google.protobuf.Descriptors;
import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.FieldDescriptor;
import com.google.protobuf.DynamicMessage;

/**
 * <b>配置握手的模拟客户端</b>（cmd {@code 90_1_0}）：把「客户端本地有哪些族、各是什么版本」发上去，
 * 打印服务端回了什么。用于在<b>没有真客户端</b>的情况下把热更链路第 3 步跑通。
 *
 * <p><b>为什么不走引擎的 {@code ProtobufDescriptorPool}</b>：那是进程级单例，且描述符池是
 * <b>整体替换</b>语义。本类经常与引擎跑在同一个 JVM 里（{@code ServerLauncherProbe}），
 * 往那个池里加载我们的 {@code .ds} 会把外部工程的描述符<b>全部冲掉</b> ——
 * 症状是服务端随后解析不了登录等既有 cmd。所以这里直接从 {@code .ds} 的字节
 * 自己建 {@link Descriptors.FileDescriptor}，只在本地用。
 *
 * <p><b>线格式</b>（与引擎的 {@code AbstractCmdPbRequest} 一致，无序号帧 + Protobuf 载荷）：
 * <pre>
 *   [int32 byteNum][byte type=2][byte cmdLen][cmd UTF-8][protobuf bytes]
 * </pre>
 * {@code byteNum} 是「type + cmdLen + cmd + 载荷」的字节数；cmd 长度前缀 1 字节。
 *
 * <p><b>用法</b>（不启动引擎，只连已有进程）：
 * <pre>{@code
 * java ... com.zyd.game.gameserver.ops.ConfigHandshakeClient \
 *      --port=60431 --ds=game-platform/proto/com/zyd/game/gameserver/module/activity/ds/config_handshake.ds --client=probe_reward=0
 * }</pre>
 * {@code --client=族=版本} 可重复；省略 = 上报「我什么都没有」。
 */
public final class ConfigHandshakeClient {

    /** 扩展消息（无序号）的帧类型，与 {@code LoginClient} 同一个值。 */
    static final int TYPE_EXTENSION_WITHOUT_SEQ = 2;

    /** 自有 cmd（与 {@code ConfigHandshakeListeners.CMD} 必须一致）。 */
    static final String CMD = "90_1_0";

    private ConfigHandshakeClient() {
    }

    /** 一次握手的结论（只取判据要用的字段）。 */
    static final class Result {

        final String status;

        final List<String> consistentFamilies;

        final Map<String, Long> payloadVersions;

        final Map<String, Map<String, String>> payloadEntries;

        Result(String status, List<String> consistentFamilies, Map<String, Long> payloadVersions,
               Map<String, Map<String, String>> payloadEntries) {
            this.status = status;
            this.consistentFamilies = consistentFamilies;
            this.payloadVersions = payloadVersions;
            this.payloadEntries = payloadEntries;
        }

        @Override
        public String toString() {
            return "status=" + status + " consistent=" + consistentFamilies
                    + " payloads=" + payloadVersions;
        }
    }

    /**
     * 发一次握手并读回响应。
     *
     * @param socket        已连上服务端的连接
     * @param dsFile        {@code config_handshake.ds}（{@code protoc} 产出）
     * @param clientVersion 客户端本地版本（族 → 版本）；空表 = 「我什么都没有」
     */
    static Result handshake(Socket socket, Path dsFile, Map<String, Long> clientVersion) throws Exception {
        Descriptor requestType = loadMessageType(dsFile, "ConfigHandshakeRequest");
        Descriptor responseType = loadMessageType(dsFile, "ConfigHandshakeResponse");
        byte[] payload = buildRequest(requestType, clientVersion);
        writeFrame(socket, CMD, payload);
        byte[] responseBytes = readFrame(socket, CMD);
        return parseResponse(responseType, responseBytes);
    }

    // ------------------------------------------------------------------ protobuf（本地描述符）

    /**
     * 从 {@code .ds} 里取一个消息类型，<b>不碰进程级单例池</b>。
     *
     * <p>本工程的 {@code .ds} 没有 import（见 {@code config_handshake.proto}），
     * 所以只需要把文件集里的第一个 {@code FileDescriptorProto} 建出来。
     */
    private static Descriptor loadMessageType(Path dsFile, String messageName) throws IOException {
        byte[] bytes = Files.readAllBytes(dsFile);
        FileDescriptorSet set = FileDescriptorSet.parseFrom(bytes);
        if (set.getFileCount() == 0) {
            throw new IllegalStateException("描述符集里没有文件：" + dsFile.toAbsolutePath());
        }
        try {
            Descriptors.FileDescriptor file = Descriptors.FileDescriptor.buildFrom(
                    set.getFile(0), new Descriptors.FileDescriptor[0]);
            Descriptor type = file.findMessageTypeByName(messageName);
            if (type == null) {
                throw new IllegalStateException("描述符集里没有消息「" + messageName + "」：" + dsFile);
            }
            return type;
        } catch (Descriptors.DescriptorValidationException e) {
            throw new IllegalStateException("描述符集建不起来：" + dsFile.toAbsolutePath(), e);
        }
    }

    private static byte[] buildRequest(Descriptor requestType, Map<String, Long> clientVersion) {
        FieldDescriptor entriesField = requestType.findFieldByName("entries");
        if (entriesField == null) {
            throw new IllegalStateException("ConfigHandshakeRequest 里没有 entries 字段（协议被改过？）");
        }
        Descriptor entryType = entriesField.getMessageType();
        FieldDescriptor familyField = entryType.findFieldByName("family");
        FieldDescriptor versionField = entryType.findFieldByName("version");
        List<DynamicMessage> entries = new ArrayList<DynamicMessage>(clientVersion.size());
        for (Map.Entry<String, Long> entry : clientVersion.entrySet()) {
            entries.add(DynamicMessage.newBuilder(entryType)
                    .setField(familyField, entry.getKey())
                    .setField(versionField, entry.getValue())
                    .build());
        }
        return DynamicMessage.newBuilder(requestType)
                .setField(entriesField, entries)
                .build()
                .toByteArray();
    }

    private static Result parseResponse(Descriptor responseType, byte[] bytes) throws IOException {
        DynamicMessage message = DynamicMessage.parseFrom(responseType, bytes);
        FieldDescriptor statusField = responseType.findFieldByName("status");
        String status = statusField == null ? "" : String.valueOf(message.getField(statusField));

        List<String> consistent = new ArrayList<String>();
        FieldDescriptor consistentField = responseType.findFieldByName("consistent");
        if (consistentField != null) {
            Descriptor entryType = consistentField.getMessageType();
            FieldDescriptor familyField = entryType.findFieldByName("family");
            for (Object item : (List<?>) message.getField(consistentField)) {
                consistent.add(String.valueOf(((DynamicMessage) item).getField(familyField)));
            }
        }

        Map<String, Long> payloadVersions = new LinkedHashMap<String, Long>();
        Map<String, Map<String, String>> payloadEntries = new LinkedHashMap<String, Map<String, String>>();
        FieldDescriptor payloadsField = responseType.findFieldByName("payloads");
        if (payloadsField != null) {
            Descriptor payloadType = payloadsField.getMessageType();
            FieldDescriptor familyField = payloadType.findFieldByName("family");
            FieldDescriptor versionField = payloadType.findFieldByName("version");
            FieldDescriptor entriesField = payloadType.findFieldByName("entries");
            Descriptor entryType = entriesField.getMessageType();
            FieldDescriptor keyField = entryType.findFieldByName("key");
            FieldDescriptor valueField = entryType.findFieldByName("value");
            for (Object item : (List<?>) message.getField(payloadsField)) {
                DynamicMessage payload = (DynamicMessage) item;
                String family = String.valueOf(payload.getField(familyField));
                payloadVersions.put(family, (Long) payload.getField(versionField));
                Map<String, String> entries = new LinkedHashMap<String, String>();
                for (Object entryItem : (List<?>) payload.getField(entriesField)) {
                    DynamicMessage entry = (DynamicMessage) entryItem;
                    entries.put(String.valueOf(entry.getField(keyField)),
                            String.valueOf(entry.getField(valueField)));
                }
                payloadEntries.put(family, entries);
            }
        }
        return new Result(status, consistent, payloadVersions, payloadEntries);
    }

    // ------------------------------------------------------------------ 帧

    private static void writeFrame(Socket socket, String cmd, byte[] payload) throws IOException {
        byte[] cmdBytes = cmd.getBytes(StandardCharsets.UTF_8);
        DataOutputStream out = new DataOutputStream(socket.getOutputStream());
        out.writeInt(1 + 1 + cmdBytes.length + payload.length);
        out.writeByte(TYPE_EXTENSION_WITHOUT_SEQ);
        out.writeByte(cmdBytes.length);
        out.write(cmdBytes);
        out.write(payload);
        out.flush();
    }

    /**
     * 读到目标 cmd 的帧为止；其它帧（会话注册、通知）打一行跳过 ——
     * 与 {@code LoginClient} 同一个理由：服务端可能先推一帧别的。
     */
    private static byte[] readFrame(Socket socket, String expectedCmd) throws IOException {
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
                throw new IllegalStateException("帧长度非法：byteNum=" + byteNum + " cmdLen=" + cmdLen);
            }
            byte[] payload = new byte[payloadLen];
            in.readFully(payload);
            if (!expectedCmd.equals(cmd)) {
                System.out.println("HANDSHAKE_SKIP_FRAME type=" + type + " cmd=" + cmd);
                continue;
            }
            return payload;
        }
    }

    // ------------------------------------------------------------------ 独立入口

    public static void main(String[] args) throws Exception {
        int port = 0;
        Path ds = null;
        Map<String, Long> clientVersion = new LinkedHashMap<String, Long>();
        for (String arg : args) {
            if (arg.startsWith("--port=")) {
                port = Integer.parseInt(arg.substring("--port=".length()).trim());
            } else if (arg.startsWith("--ds=")) {
                ds = Path.of(arg.substring("--ds=".length()).trim());
            } else if (arg.startsWith("--client=")) {
                String pair = arg.substring("--client=".length()).trim();
                int equals = pair.indexOf('=');
                if (equals <= 0) {
                    throw new IllegalArgumentException("--client 要写成 族=版本：" + pair);
                }
                clientVersion.put(pair.substring(0, equals).trim(),
                        Long.parseLong(pair.substring(equals + 1).trim()));
            } else {
                System.err.println("不认识的参数：" + arg);
                System.err.println("用法：--port=<端口> --ds=<config_handshake.ds> [--client=族=版本 ...]");
                System.exit(2);
                return;
            }
        }
        if (port <= 0 || ds == null) {
            System.err.println("用法：--port=<端口> --ds=<config_handshake.ds> [--client=族=版本 ...]");
            System.exit(2);
            return;
        }
        try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), port)) {
            socket.setSoTimeout(20_000);
            Result result = handshake(socket, ds, clientVersion);
            System.out.println("HANDSHAKE_RESULT " + result);
            for (Map.Entry<String, Map<String, String>> entry : result.payloadEntries.entrySet()) {
                System.out.println("HANDSHAKE_PAYLOAD family=" + entry.getKey()
                        + " version=" + result.payloadVersions.get(entry.getKey())
                        + " entries=" + entry.getValue());
            }
        }
    }
}
