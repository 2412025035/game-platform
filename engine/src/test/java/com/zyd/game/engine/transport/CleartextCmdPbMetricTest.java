package com.zyd.game.engine.transport;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.Deflater;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.zyd.game.engine.GameServerEngine;
import com.zyd.game.engine.api.message.MessageTypes;
import com.zyd.game.engine.api.metrics.EngineMetrics;
import com.zyd.game.engine.config.SystemPropertyKeys;
import com.zyd.game.engine.handler.EMessageHandler;
import com.zyd.game.engine.message.cmd.CmdWireFixture;
import com.zyd.game.engine.transport.tcp.TCPNettyEngine;

/**
 * 帧压缩的<b>灰度判据</b>：明文 CmdPb 请求与压缩帧各计一列（2026-12-10）。
 *
 * <h2>它替掉的是什么</h2>
 * 原设计有一个 {@code requireCompressedRequests} 开关（服务端强制要求压缩请求），判定不做 ——
 * 因为它无法对心跳生效（6 字节压完必然回落明文 → 被拒 → 心跳失败 → 玩家规律性掉线）。
 * 但那个开关<b>想要的东西</b>（"还有多少流量没走压缩"）是有用的，所以改成计数：
 * 行为零变化，只多一个可观测信号。
 *
 * <h2>口径（这条用例就是口径的定义）</h2>
 * <ul>
 *   <li>明文 CmdPb（类型 2/4）→ {@code onCleartextCmdPbRequest} +1；</li>
 *   <li>压缩帧（103）→ <b>不</b>计 cleartext（它内层是 CmdPb，但线上不是明文）；</li>
 *   <li>心跳（3）/ admin（1）→ <b>不</b>计 cleartext（它们本来就不该压缩）；</li>
 *   <li>每个明文 CmdPb 帧都必须被计到 —— 漏计会让灰度比例偏高。</li>
 * </ul>
 *
 * <p><b>1:1 敏感性验证</b>：把 {@code processOneMessage} 里 {@code isCmdPbType(msgType)} 的判断
 * 改成恒 {@code true} → {@link #heartbeatIsNotCountedAsCleartext()} 失败；
 * 把整段删掉 → {@link #cleartextCmdPbIsCounted()} 失败。
 *
 * <p>并发约定：真 socket；计数用 {@code AtomicInteger}（IO 线程写、用例线程读）。
 */
public class CleartextCmdPbMetricTest {

    private static final int WAIT_MS = 5000;

    private final AtomicInteger cleartextFrames = new AtomicInteger();
    private final AtomicInteger compressedFrames = new AtomicInteger();
    private final List<Byte> cleartextTypes = new ArrayList<Byte>();

    private String originalConfigPath;
    private String originalWorkspacePath;
    private String originalProtoDescPath;
    private String originalProtoMappingPath;

    @Before
    public void saveProperties() {
        originalConfigPath = System.getProperty(SystemPropertyKeys.CONFIG_PATH);
        originalWorkspacePath = System.getProperty(SystemPropertyKeys.WORKSPACE_CONFIG_PATH);
        originalProtoDescPath = System.getProperty(SystemPropertyKeys.PROTO_DESCRIPTOR_SET_PATH);
        originalProtoMappingPath = System.getProperty(SystemPropertyKeys.PROTO_MAPPING_PATH);
    }

    @After
    public void restore() {
        restore(SystemPropertyKeys.CONFIG_PATH, originalConfigPath);
        restore(SystemPropertyKeys.WORKSPACE_CONFIG_PATH, originalWorkspacePath);
        restore(SystemPropertyKeys.PROTO_DESCRIPTOR_SET_PATH, originalProtoDescPath);
        restore(SystemPropertyKeys.PROTO_MAPPING_PATH, originalProtoMappingPath);
    }

    private static void restore(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }

    @Test
    public void cleartextCmdPbIsCounted() throws Throwable {
        GameServerEngine engine = startEngine();
        TransportManager transportManager = engine.getTransportManager();
        try (Socket socket = connect(transportManager)) {
            roundTrip(socket, requestFrame(7));
            roundTrip(socket, requestFrame(8));

            assertEquals("两条明文 CmdPb 必须各计一次", 2, cleartextFrames.get());
            assertEquals("压缩类型不能混进 cleartext（它是 103，不是 CmdPb）",
                    0, compressedFrames.get());
            for (Byte type : cleartextTypes) {
                assertEquals("计数只应记 CmdPb 族（2/4），实际记到 " + type,
                        (int) EMessageHandler.CMD_PB_WITHOUT_SEQ.type, (int) type);
            }
        } finally {
            rollback(engine);
        }
    }

    @Test
    public void compressedFrameIsNotCountedAsCleartext() throws Throwable {
        GameServerEngine engine = startEngine();
        TransportManager transportManager = engine.getTransportManager();
        try (Socket socket = connect(transportManager)) {
            // 一条压缩请求 + 一条明文请求
            roundTrip(socket, compressedFrame(EMessageHandler.CMD_PB_WITHOUT_SEQ.type,
                    innerBody(varintField(6))));
            roundTrip(socket, requestFrame(9));

            assertEquals("压缩请求不应计入 cleartext（线上类型是 103）", 1, cleartextFrames.get());
            assertEquals("压缩帧本身要被 onCompressedFrame 看到", 1, compressedFrames.get());
        } finally {
            rollback(engine);
        }
    }

    @Test
    public void heartbeatIsNotCountedAsCleartext() throws Throwable {
        GameServerEngine engine = startEngine();
        TransportManager transportManager = engine.getTransportManager();
        try (Socket socket = connect(transportManager)) {
            // 心跳：类型 3，载荷是 protobuf {clientTimestamp: double}（字段号 1，wire type 1）
            byte[] heartbeatBody = new byte[]{0x09, 0, 0, 0, 0, 0, 0, 0, 0};
            roundTrip(socket, frame(MessageTypes.PING_PONG, heartbeatBody));

            assertEquals("心跳不该计入 cleartext —— 它本来就不压缩（6 字节压完更大），"
                            + "算进来会让灰度比例永久偏高、失去判读价值",
                    0, cleartextFrames.get());
        } finally {
            rollback(engine);
        }
    }

    // ------------------------------------------------------------------

    private Socket connect(TransportManager transportManager) throws IOException {
        int port = transportManager.getTransportEngines().get(0).getBoundPort();
        assertTrue("TCP 引擎必须绑到 OS 分配的端口，实际=" + port, port > 0);
        Socket socket = new Socket();
        socket.connect(new InetSocketAddress("127.0.0.1", port), WAIT_MS);
        socket.setSoTimeout(WAIT_MS);
        return socket;
    }

    private static void rollback(GameServerEngine engine) {
        engine.getTransportManager().rollback();
        engine.getMessageHandlerFactory().rollback();
        engine.getExtensionManager().rollback();
    }

    private GameServerEngine startEngine() throws Throwable {
        Path baseDir = Files.createTempDirectory("xtpb-cleartext-base");
        Path workspaceDir = Files.createTempDirectory("xtpb-cleartext-workspace");
        Path protoDir = Files.createTempDirectory("xtpb-cleartext-proto");
        CmdWireFixture.write(protoDir);
        Files.writeString(baseDir.resolve("transport.yaml"), String.join("\n",
                "transportEngines:",
                "  - className: \"" + TCPNettyEngine.class.getName() + "\"",
                "    port: 0",
                ""), StandardCharsets.UTF_8);
        Files.writeString(baseDir.resolve("extension.yaml"), String.join("\n",
                "extensionFactory:",
                "  extensions:",
                "    - id: 1",
                "      className: \"" + CmdPbEndToEndExtension.class.getName() + "\"",
                ""), StandardCharsets.UTF_8);
        System.setProperty(SystemPropertyKeys.CONFIG_PATH, baseDir.toString());
        System.setProperty(SystemPropertyKeys.WORKSPACE_CONFIG_PATH,
                workspaceDir.resolve("workspace.yaml").toString());
        System.setProperty(SystemPropertyKeys.PROTO_DESCRIPTOR_SET_PATH, protoDir.toString());
        System.setProperty(SystemPropertyKeys.PROTO_MAPPING_PATH, protoDir.toString());

        GameServerEngine engine = new GameServerEngine();
        engine.getConfig().execute();
        engine.setMetrics(new EngineMetrics() {
            @Override
            public void onCleartextCmdPbRequest(byte msgType) {
                cleartextFrames.incrementAndGet();
                cleartextTypes.add(msgType);
            }

            @Override
            public void onCompressedFrame(boolean ok, int wireBytes, int plainBytes) {
                compressedFrames.incrementAndGet();
            }
        });
        engine.getExtensionManager().execute();
        engine.getMessageHandlerFactory().execute();
        engine.getTransportManager().execute();
        return engine;
    }

    // ------------------------------------------------------------------ 线格式

    private static byte[] varintField(int value) {
        assertTrue("本用例只发小于 128 的值（单字节 varint），实际=" + value, value >= 0 && value < 128);
        return new byte[]{0x08, (byte) value};
    }

    private static byte[] innerBody(byte[] payload) {
        byte[] cmd = CmdWireFixture.CMD.getBytes(StandardCharsets.US_ASCII);
        ByteBuffer buffer = ByteBuffer.allocate(1 + cmd.length + payload.length);
        buffer.put((byte) cmd.length);
        buffer.put(cmd);
        buffer.put(payload);
        return buffer.array();
    }

    private static byte[] requestFrame(int value) {
        return frame(EMessageHandler.CMD_PB_WITHOUT_SEQ.type, innerBody(varintField(value)));
    }

    private static byte[] frame(byte type, byte[] body) {
        int length = 1 + body.length;
        byte[] out = new byte[4 + length];
        out[0] = (byte) (length >>> 24);
        out[1] = (byte) (length >>> 16);
        out[2] = (byte) (length >>> 8);
        out[3] = (byte) length;
        out[4] = type;
        System.arraycopy(body, 0, out, 5, body.length);
        return out;
    }

    private static byte[] compressedFrame(byte innerType, byte[] innerBody) {
        Deflater deflater = new Deflater();
        byte[] compressed;
        try {
            deflater.setInput(innerBody);
            deflater.finish();
            byte[] scratch = new byte[innerBody.length + 64];
            int length = 0;
            while (!deflater.finished()) {
                length += deflater.deflate(scratch, length, scratch.length - length);
            }
            compressed = new byte[length];
            System.arraycopy(scratch, 0, compressed, 0, length);
        } finally {
            deflater.end();
        }
        int bodyLength = 1 + 1 + 4 + compressed.length;
        ByteBuffer buffer = ByteBuffer.allocate(4 + bodyLength);
        buffer.putInt(bodyLength);
        buffer.put(MessageTypes.COMPRESSED_ENVELOPE);
        buffer.put(innerType);
        buffer.putInt(innerBody.length);
        buffer.put(compressed);
        return buffer.array();
    }

    private static byte[] roundTrip(Socket socket, byte[] request) throws IOException {
        socket.getOutputStream().write(request);
        socket.getOutputStream().flush();
        InputStream in = socket.getInputStream();
        int bodyLength = readInt(in);
        byte[] response = new byte[4 + bodyLength];
        writeInt(response, bodyLength);
        readFully(in, response, 4, bodyLength);
        return response;
    }

    private static int readInt(InputStream in) throws IOException {
        byte[] buffer = new byte[4];
        readFully(in, buffer, 0, 4);
        return ((buffer[0] & 0xFF) << 24) | ((buffer[1] & 0xFF) << 16)
                | ((buffer[2] & 0xFF) << 8) | (buffer[3] & 0xFF);
    }

    private static void writeInt(byte[] target, int value) {
        target[0] = (byte) (value >>> 24);
        target[1] = (byte) (value >>> 16);
        target[2] = (byte) (value >>> 8);
        target[3] = (byte) value;
    }

    private static void readFully(InputStream in, byte[] buffer, int offset, int length) throws IOException {
        int read = 0;
        while (read < length) {
            int n = in.read(buffer, offset + read, length - read);
            if (n < 0) {
                throw new IOException("连接在读完 " + length + " 字节之前就关了（已读 " + read + "）");
            }
            read += n;
        }
    }
}
