package com.zyd.game.gameserver.crossserver;

import com.zyd.game.base.util.LogLevel;
import com.zyd.game.base.util.LogSink;
import com.zyd.game.rpc.core.RpcServer;
import com.zyd.game.rpc.crossserver.CrossServerClient;
import com.zyd.game.rpc.peer.PeerCallHandler;
import com.zyd.game.rpc.peer.PeerCallServer;
import com.zyd.game.rpc.peer.PeerResult;
import io.grpc.StatusRuntimeException;
import org.junit.After;
import org.junit.Test;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.Assert.*;

/**
 * <b>游戏服侧跨服网关的端到端</b>：真 gRPC loopback（端口 {@code 0} 由系统分配）。
 *
 * <p><b>为什么用真 loopback 而不是替身客户端</b>：这一层的价值是「把一次调用发出去、把结论解回来」，
 * 中间隔着 gRPC 的帧、marshaller、deadline 与 <b>context 里的版本 / 组号解码</b>。
 * 替身客户端只能证明「调用形状对」，证明不了「结论解得对」。
 *
 * <p><b>五条断言对应五个会被踩到的边界</b>：
 * <ul>
 *   <li>调用成功，且版本与组号从响应 context 里解出来（不是从请求里照抄）；</li>
 *   <li>不带版本的诊断调用（{@code 0} = 不校验）能通；</li>
 *   <li>对端不可达时<b>抛传输异常</b>（「没拿到结论」不能折成「拿到了失败」）；</li>
 *   <li>{@code close()} 可重复调用，且只打一次停止日志；</li>
 *   <li>未配置时什么都不起（默认关闭），配置了就从文件读。</li>
 * </ul>
 *
 * <p><b>这里用的是通用互调服务端（{@link PeerCallServer}）而不是跨服进程</b>：网关只依赖
 * 「对端按 operation 分发」这一件事。用跨服进程会把战区路由也拉进来，而那条链路由
 * {@code server-rpc} 的 {@code CrossServerEndToEndTest} 覆盖 —— 这里只钉装配。
 */
public class CrossServerGatewayTest {

    private static final long DEADLINE_MS = 5_000L;

    private static final String PURPOSE = "ranking";

    private final RecordingSink logs = new RecordingSink();

    private final String previousProperty = System.getProperty(CrossServerGatewayConfig.CONFIG_PATH_PROPERTY);

    private RpcServer server;

    @After
    public void tearDown() {
        if (server != null) {
            server.close();
            server = null;
        }
        if (previousProperty == null) {
            System.clearProperty(CrossServerGatewayConfig.CONFIG_PATH_PROPERTY);
        } else {
            System.setProperty(CrossServerGatewayConfig.CONFIG_PATH_PROPERTY, previousProperty);
        }
    }

    @Test
    public void shouldCallThroughTheGatewayAndDecodeTheReply() {
        startServer();
        CrossServerGateway gateway = CrossServerGateway.start(
                new CrossServerGatewayConfig(PURPOSE, "127.0.0.1", server.port(), DEADLINE_MS), logs);
        try {
            byte[] payload = "hello".getBytes(StandardCharsets.UTF_8);

            CrossServerClient.Reply reply = gateway.call(1L, 3, "echo", payload);

            assertEquals("调用必须成功，实际：" + reply.message(), CrossServerClient.Status.OK, reply.status());
            assertArrayEquals("负载必须原样带回", payload, reply.payload());
            assertEquals("版本要从响应 context 解出来", 1L, reply.snapshotVersion());
            assertEquals("组号要从响应 context 解出来", 7, reply.groupIndex());
            assertTrue("启动要有网关级日志", logs.events().contains(CrossServerGateway.EVENT_STARTED));
        } finally {
            gateway.close();
        }
    }

    @Test
    public void diagnosticCallShouldNotRequireAVersion() {
        startServer();
        CrossServerGateway gateway = CrossServerGateway.start(
                new CrossServerGatewayConfig(PURPOSE, "127.0.0.1", server.port(), DEADLINE_MS), logs);
        try {
            CrossServerClient.Reply reply = gateway.call(3, "echo", new byte[0]);

            assertEquals("0 = 不校验（只用于诊断）", CrossServerClient.Status.OK, reply.status());
            assertEquals(0L, reply.snapshotVersion());
        } finally {
            gateway.close();
        }
    }

    @Test
    public void unreachablePeerShouldThrowInsteadOfReturningAFailedReply() throws IOException {
        int deadPort = unusedPort();
        CrossServerGateway gateway = CrossServerGateway.start(
                new CrossServerGatewayConfig(PURPOSE, "127.0.0.1", deadPort, 500L), logs);
        try {
            gateway.call(1L, 3, "echo", new byte[0]);
            fail("连不上必须抛传输异常（「没拿到结论」不能折成「拿到了失败」）");
        } catch (StatusRuntimeException expected) {
            // 传输故障：调用方据此决定重试 / 告警，与业务结论的处置完全不同。
            assertFalse("消息里要有对端地址或状态，实际：" + expected.getMessage(),
                    expected.getMessage() == null || expected.getMessage().isBlank());
        } finally {
            gateway.close();
        }
    }

    @Test
    public void closeShouldBeIdempotentAndLogOnce() {
        startServer();
        CrossServerGateway gateway = CrossServerGateway.start(
                new CrossServerGatewayConfig(PURPOSE, "127.0.0.1", server.port(), DEADLINE_MS), logs);

        gateway.close();
        gateway.close();

        assertEquals("close 可重复调用，但停止日志只该有一条", 1,
                logs.count(CrossServerGateway.EVENT_STOPPED));
    }

    @Test
    public void shouldBeDisabledWhenNotConfigured() {
        System.clearProperty(CrossServerGatewayConfig.CONFIG_PATH_PROPERTY);

        assertFalse("默认关闭", CrossServerGateway.startIfConfigured(logs).isPresent());
        assertTrue("要留一行说明（否则「为什么跨服调用不可用」在日志里查不到）",
                logs.events().contains(CrossServerGateway.EVENT_DISABLED));
    }

    @Test
    public void shouldStartFromTheConfiguredFile() throws IOException {
        startServer();
        Path config = Files.createTempFile("crossserver-client-", ".properties");
        try {
            Files.writeString(config, "# 游戏服跨服客户端配置（用例生成）\n"
                    + "purpose=" + PURPOSE + "\n"
                    + "host=127.0.0.1\n"
                    + "port=" + server.port() + "\n"
                    + "deadlineMs=3000\n", StandardCharsets.UTF_8);
            System.setProperty(CrossServerGatewayConfig.CONFIG_PATH_PROPERTY, config.toString());

            Optional<CrossServerGateway> gateway = CrossServerGateway.startIfConfigured(logs);
            assertTrue("配了文件就必须起网关", gateway.isPresent());
            try {
                assertEquals(PURPOSE, gateway.get().purpose());
                assertEquals(CrossServerClient.Status.OK,
                        gateway.get().call(1L, 1, "echo", new byte[0]).status());
            } finally {
                gateway.get().close();
            }
        } finally {
            Files.deleteIfExists(config);
        }
    }

    // ------------------------------------------------------------------ 测试样例

    /** 一个「回显负载 + 回填版本与组号」的通用互调服务端。 */
    private void startServer() {
        Map<String, PeerCallHandler> handlers = Map.of("echo", call -> PeerResult.of(call.payload(), Map.of(
                "snapshot_version", call.contextOrEmpty("snapshot_version"),
                "group_index", "7")));
        server = RpcServer.start(0, new PeerCallServer(handlers).bind());
    }

    private static int unusedPort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    /** 只记事件名（形状由 {@code Logs} 与发布侧的用例钉住）。 */
    private static final class RecordingSink implements LogSink {

        private final List<String> events = Collections.synchronizedList(new ArrayList<>());

        @Override
        public void log(LogLevel level, String event, Map<String, Object> fields) {
            events.add(event);
        }

        private List<String> events() {
            return List.copyOf(events);
        }

        private long count(String event) {
            return events.stream().filter(event::equals).count();
        }
    }
}
