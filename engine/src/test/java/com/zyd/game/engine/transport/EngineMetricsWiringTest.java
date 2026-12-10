package com.zyd.game.engine.transport;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.zyd.game.engine.GameServerEngine;
import com.zyd.game.engine.api.metrics.EngineMetrics;
import com.zyd.game.engine.config.SystemPropertyKeys;
import com.zyd.game.engine.handler.EMessageHandler;
import com.zyd.game.engine.message.cmd.CmdWireFixture;
import com.zyd.game.engine.transport.tcp.TCPNettyEngine;

/**
 * P2-1：{@link EngineMetrics} 必须被<b>真正接线</b>（不是只有一个接口）。
 *
 * <h2>它守什么</h2>
 * 一次真实的 TCP 心跳往返必须产生：入站帧、出站响应、请求完成、会话建立；
 * 客户端断开后（会话处理任务 500ms 一轮）必须产生会话关闭。任一处漏接线，
 * 对应计数就会停在 0 —— 而"指标没数据"与"服务没流量"在监控上看起来一模一样。
 *
 * <p>本用例只跑"配置 → 处理器表 → 传输层"三段，不执行整条 {@code engine.start()}
 * （后者会关掉进程级 actor runtime，污染同 JVM 的其它用例）。
 *
 * <p><b>1:1 敏感性验证</b>：删掉 {@code AbstractInboundHandler.processOneMessage} 里的
 * {@code onInboundFrame} 调用，{@link #metricsReceiveInboundOutboundAndRequestEvents()} 失败。
 *
 * <p>并发约定：JUnit 默认单线程；端口用 0。
 */
public class EngineMetricsWiringTest {

    private static final int WAIT_MS = 5000;
    private static final byte PING_PONG = EMessageHandler.PING_PONG.type;

    private String originalConfigPath;
    private String originalWorkspacePath;
    private String originalProtoDescPath;
    private String originalProtoMappingPath;

    private GameServerEngine engine;
    private TransportManager transportManager;

    @Before
    public void saveProperties() {
        originalConfigPath = System.getProperty(SystemPropertyKeys.CONFIG_PATH);
        originalWorkspacePath = System.getProperty(SystemPropertyKeys.WORKSPACE_CONFIG_PATH);
        originalProtoDescPath = System.getProperty(SystemPropertyKeys.PROTO_DESCRIPTOR_SET_PATH);
        originalProtoMappingPath = System.getProperty(SystemPropertyKeys.PROTO_MAPPING_PATH);
    }

    @After
    public void stopAndRestore() {
        try {
            if (transportManager != null) {
                transportManager.rollback();
            }
            if (engine != null) {
                engine.getMessageHandlerFactory().rollback();
            }
        } finally {
            restore(SystemPropertyKeys.CONFIG_PATH, originalConfigPath);
            restore(SystemPropertyKeys.WORKSPACE_CONFIG_PATH, originalWorkspacePath);
            restore(SystemPropertyKeys.PROTO_DESCRIPTOR_SET_PATH, originalProtoDescPath);
            restore(SystemPropertyKeys.PROTO_MAPPING_PATH, originalProtoMappingPath);
        }
    }

    private static void restore(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }

    @Test
    public void metricsReceiveInboundOutboundAndRequestEvents() throws Throwable {
        RecordingMetrics metrics = new RecordingMetrics();
        startEngine(metrics);

        int port = transportManager.getTransportEngines().get(0).getBoundPort();
        Socket socket = new Socket();
        socket.connect(new InetSocketAddress("127.0.0.1", port), WAIT_MS);
        socket.setSoTimeout(WAIT_MS);
        try {
            assertEquals("心跳必须正常回包（否则下面的计数断言没有意义）", PING_PONG, pingPong(socket));
        } finally {
            socket.close();
        }

        // onRequestHandled 在响应写出<b>之后</b>才执行（它统计的是"分发完成"），所以客户端收到回包
        // 时服务端线程可能还没走到 finally —— 必须轮询等待，不能"收到回包就断言计数"。
        long handledDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (metrics.handled.get() == 0 && System.nanoTime() < handledDeadline) {
            Thread.sleep(20);
        }

        assertTrue("入站帧计数必须 > 0（漏了 onInboundFrame 接线）：inbound=" + metrics.inboundFrames
                        + ", outbound=" + metrics.outboundFrames + ", handled=" + metrics.handled,
                metrics.inboundFrames.get() > 0);
        assertTrue("出站响应计数必须 > 0（漏了 onOutboundFrame 接线）：inbound=" + metrics.inboundFrames
                        + ", outbound=" + metrics.outboundFrames + ", handled=" + metrics.handled,
                metrics.outboundFrames.get() > 0);
        assertTrue("请求完成计数必须 > 0（漏了 onRequestHandled 接线）：inbound=" + metrics.inboundFrames
                        + ", outbound=" + metrics.outboundFrames + ", handled=" + metrics.handled
                        + ", failures=" + metrics.failures,
                metrics.handled.get() > 0);
        assertEquals("正常心跳不应记成失败", 0, metrics.failures.get());
        assertTrue("会话建立计数必须 > 0（漏了 onSessionOpened 接线）", metrics.sessionsOpened.get() > 0);

        // 会话关闭发生在"会话处理任务"（500ms 一轮）里：给 3 秒余量。
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (metrics.sessionsClosed.get() == 0 && System.nanoTime() < deadline) {
            Thread.sleep(50);
        }
        assertTrue("客户端断开后会话关闭计数必须 > 0（漏了 onSessionClosed 接线）",
                metrics.sessionsClosed.get() > 0);
    }

    /**
     * 出站字节数必须等于<b>客户端在线上实际收到的整帧长度</b>（不是 body 长度，也不是估算值）。
     *
     * <p>
     * <b>为什么用"和客户端读到的长度逐字节相等"作判据</b>：这个指标的用途是让运维算出
     * 出口利用率与"压缩省了百分之几"（见 {@code docs/07-frame-compression.md} 七·七）。
     * 一旦它少算 4 字节长度前缀、或多乘了收件人数，算出来的带宽就会偏 —— 而偏了的数字
     * 比没有数字更糟（会让人按错的容量做决定）。所以判据必须与线上字节 1:1。
     *
     * <p>
     * <b>1:1 敏感性验证</b>：把 {@code SessionManager.sendResponseToSession} 里的
     * {@code frameBytes} 改成 {@code byteBuf.readableBytes() - 5}（漏掉帧头）→ 本条失败；
     * 把上报移到 {@code writeOutByteBuf} 之后（此时 readerIndex 已推进）→ 本条同样失败（计成 0 被跳过）。
     */
    @Test
    public void outboundBytesMatchWireBytes() throws Throwable {
        RecordingMetrics metrics = new RecordingMetrics();
        startEngine(metrics);

        int port = transportManager.getTransportEngines().get(0).getBoundPort();
        Socket socket = new Socket();
        socket.connect(new InetSocketAddress("127.0.0.1", port), WAIT_MS);
        socket.setSoTimeout(WAIT_MS);
        int wireBytes;
        try {
            wireBytes = pingPongFrame(socket);
        } finally {
            socket.close();
        }

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (metrics.outboundBytes.get() == 0 && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertEquals("出站字节数必须等于客户端收到的整帧长度（长度前缀 4 + 类型 1 + 体）："
                        + "metric=" + metrics.outboundBytes.get() + ", wire=" + wireBytes,
                wireBytes, metrics.outboundBytes.get());
    }

    /** 建引擎、读配置、挂传输层；只到"可以连上去"为止，不跑 {@code engine.start()}。 */
    private void startEngine(EngineMetrics metrics) throws Throwable {
        Path baseDir = Files.createTempDirectory("engine-metrics-base");
        Path workspaceDir = Files.createTempDirectory("engine-metrics-workspace");
        Path protoDir = Files.createTempDirectory("engine-metrics-proto");
        CmdWireFixture.write(protoDir);
        Files.writeString(baseDir.resolve("engine.yaml"), "host: \"127.0.0.1\"" + System.lineSeparator(),
                StandardCharsets.UTF_8);
        Files.writeString(baseDir.resolve("transport.yaml"), String.join(System.lineSeparator(),
                "transportEngines:",
                "  - className: \"" + TCPNettyEngine.class.getName() + "\"",
                "    port: 0",
                ""), StandardCharsets.UTF_8);
        System.setProperty(SystemPropertyKeys.CONFIG_PATH, baseDir.toString());
        System.setProperty(SystemPropertyKeys.WORKSPACE_CONFIG_PATH,
                workspaceDir.resolve("workspace.yaml").toString());
        System.setProperty(SystemPropertyKeys.PROTO_DESCRIPTOR_SET_PATH, protoDir.toString());
        System.setProperty(SystemPropertyKeys.PROTO_MAPPING_PATH, protoDir.toString());

        engine = new GameServerEngine();
        engine.setMetrics(metrics);
        engine.getConfig().execute();
        engine.getMessageHandlerFactory().execute();
        transportManager = engine.getTransportManager();
        transportManager.execute();
    }

    @Test
    public void noopMetricsIsTheSafeDefault() {
        EngineMetrics noop = EngineMetrics.NOOP;
        // 默认实现必须能被调用、且不抛异常（未注册时的路径）。
        noop.onInboundFrame(PING_PONG, 5);
        noop.onOutboundFrame(PING_PONG, 1);
        noop.onOutboundBytes(5);
        noop.onRequestHandled(PING_PONG, 1L, true);
        noop.onRequestRejected();
        noop.onSessionOpened();
        noop.onSessionClosed();
    }

    private static int pingPong(Socket socket) throws IOException {
        OutputStream out = socket.getOutputStream();
        out.write(new byte[]{0, 0, 0, 1, PING_PONG});
        out.flush();
        InputStream in = socket.getInputStream();
        int length = 0;
        for (int i = 0; i < 4; i++) {
            int b = in.read();
            assertTrue("读长度前缀时连接已结束", b >= 0);
            length = (length << 8) | b;
        }
        assertTrue("响应长度不合理：" + length, length >= 1 && length <= 4096);
        byte[] body = new byte[length];
        int offset = 0;
        while (offset < body.length) {
            int read = in.read(body, offset, body.length - offset);
            assertTrue("读响应体时连接已结束", read >= 0);
            offset += read;
        }
        return body[0] & 0xFF;
    }

    /**
     * 发一条心跳并返回<b>客户端实际读到的整帧字节数</b>（4 字节长度前缀 + 它声明的长度）。
     * <p>
     * 返回值直接与 {@code EngineMetrics.onOutboundBytes} 的口径对齐 —— 用它做断言，
     * 才能保证"指标 = 线上字节"，而不是"指标 = 我以为的字节"。
     */
    private static int pingPongFrame(Socket socket) throws IOException {
        OutputStream out = socket.getOutputStream();
        out.write(new byte[]{0, 0, 0, 1, PING_PONG});
        out.flush();
        InputStream in = socket.getInputStream();
        int length = 0;
        for (int i = 0; i < 4; i++) {
            int b = in.read();
            assertTrue("读长度前缀时连接已结束", b >= 0);
            length = (length << 8) | b;
        }
        assertTrue("响应长度不合理：" + length, length >= 1 && length <= 4096);
        byte[] body = new byte[length];
        int offset = 0;
        while (offset < body.length) {
            int read = in.read(body, offset, body.length - offset);
            assertTrue("读响应体时连接已结束", read >= 0);
            offset += read;
        }
        return 4 + length;
    }

    /** 只记计数的指标实现（热路径上零分配）。 */
    private static final class RecordingMetrics implements EngineMetrics {
        final AtomicLong inboundFrames = new AtomicLong();
        final AtomicLong outboundFrames = new AtomicLong();
        final AtomicLong outboundBytes = new AtomicLong();
        final AtomicLong handled = new AtomicLong();
        final AtomicLong failures = new AtomicLong();
        final AtomicLong rejections = new AtomicLong();
        final AtomicInteger sessionsOpened = new AtomicInteger();
        final AtomicInteger sessionsClosed = new AtomicInteger();

        @Override
        public void onInboundFrame(byte msgType, int frameBytes) {
            inboundFrames.incrementAndGet();
        }

        @Override
        public void onOutboundFrame(byte msgType, int recipients) {
            outboundFrames.incrementAndGet();
        }

        @Override
        public void onOutboundBytes(int bytes) {
            outboundBytes.addAndGet(bytes);
        }

        @Override
        public void onRequestHandled(byte msgType, long durationNanos, boolean success) {
            handled.incrementAndGet();
            if (!success) {
                failures.incrementAndGet();
            }
        }

        @Override
        public void onRequestRejected() {
            rejections.incrementAndGet();
        }

        @Override
        public void onSessionOpened() {
            sessionsOpened.incrementAndGet();
        }

        @Override
        public void onSessionClosed() {
            sessionsClosed.incrementAndGet();
        }
    }
}
