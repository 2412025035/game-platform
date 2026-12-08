package com.zyd.game.engine.transport;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.zyd.game.engine.GameServerEngine;
import com.zyd.game.engine.api.message.MessageTypes;
import com.zyd.game.engine.config.SystemPropertyKeys;
import com.zyd.game.engine.handler.EMessageHandler;
import com.zyd.game.engine.message.cmd.CmdWireFixture;
import com.zyd.game.engine.transport.tcp.TCPNettyEngine;

/**
 * P2-2：优雅停服的 DRAINING 第一步必须<b>只停新连接、不动已建立的会话</b>。
 *
 * <h2>它守的是什么</h2>
 * 若"停监听"顺手把已有连接也关了（例如误用 {@code shutdownGracefully} 或关共享 Channel），
 * 宽限期就毫无意义：客户端会在"已经收到停服公告"之后立刻掉线。反过来，若没停监听，
 * 新连接会在排空期间继续进来，排空永远不收敛。
 * <p>
 * 本用例只跑"配置 → 处理器表 → 传输层"三段（与 {@code MultiTransportServeTest} 同样的做法），
 * 不执行整条 {@code engine.start()} —— 后者会关掉进程级 actor runtime，污染同 JVM 的其它用例。
 *
 * <p><b>1:1 敏感性验证</b>：把 {@code AbstractTransportEngine.stopAcceptingNewConnections()}
 * 改成"同时 {@code sessionManager.rollback()} + 关 Channel"，本用例的
 * {@code existingSessionKeepsWorkingAfterDrainingStarts} 会失败（旧连接被断）。
 *
 * <p>并发约定：JUnit 默认单线程；端口用 0（OS 分配）。
 */
public class GracefulDrainTest {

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
    public void drainingStopsNewConnectionsButKeepsExistingSessions() throws Throwable {
        Path baseDir = Files.createTempDirectory("engine-drain-base");
        Path workspaceDir = Files.createTempDirectory("engine-drain-workspace");
        Path protoDir = Files.createTempDirectory("engine-drain-proto");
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
        engine.getConfig().execute();
        engine.getMessageHandlerFactory().execute();
        transportManager = engine.getTransportManager();
        transportManager.execute();

        int port = transportManager.getTransportEngines().get(0).getBoundPort();
        assertTrue("端口必须真的绑上，实际=" + port, port > 0);

        Socket existing = new Socket();
        existing.connect(new InetSocketAddress("127.0.0.1", port), WAIT_MS);
        existing.setSoTimeout(WAIT_MS);
        try {
            assertEquals("排空前已建立的连接必须能正常请求-响应",
                    PING_PONG, pingPong(existing));

            // DRAINING 第一步
            transportManager.stopAcceptingNewConnections();

            assertTrue("停监听之后，新连接必须被拒绝（最多等 2 秒）", newConnectionIsRefused(port, 2000));
            assertEquals("停监听不能断开已建立的会话 —— 否则宽限期毫无意义",
                    PING_PONG, pingPong(existing));
        } finally {
            existing.close();
        }
    }

    private static boolean newConnectionIsRefused(int port, long timeoutMS) {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(timeoutMS);
        while (System.nanoTime() < deadline) {
            Socket probe = new Socket();
            try {
                probe.connect(new InetSocketAddress("127.0.0.1", port), 200);
                probe.close();
                try {
                    Thread.sleep(20);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            } catch (ConnectException refused) {
                return true;
            } catch (IOException other) {
                return true;
            } finally {
                try {
                    probe.close();
                } catch (IOException ignored) {
                    // 已关闭
                }
            }
        }
        return false;
    }

    private static int pingPong(Socket socket) throws IOException {
        OutputStream out = socket.getOutputStream();
        out.write(new byte[]{0, 0, 0, 1, PING_PONG});
        out.flush();
        InputStream in = socket.getInputStream();
        int length = readInt(in);
        assertTrue("响应长度不合理：" + length, length >= 1 && length <= 4096);
        byte[] body = new byte[length];
        readFully(in, body);
        return body[0] & 0xFF;
    }

    private static int readInt(InputStream in) throws IOException {
        int value = 0;
        for (int i = 0; i < 4; i++) {
            int b = in.read();
            if (b < 0) {
                fail("读长度前缀时连接已结束");
            }
            value = (value << 8) | b;
        }
        return value;
    }

    private static void readFully(InputStream in, byte[] buffer) throws IOException {
        int offset = 0;
        while (offset < buffer.length) {
            int read = in.read(buffer, offset, buffer.length - offset);
            if (read < 0) {
                fail("读响应体时连接已结束");
            }
            offset += read;
        }
    }
}
