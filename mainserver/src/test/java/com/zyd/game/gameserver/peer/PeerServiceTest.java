package com.zyd.game.gameserver.peer;

import com.zyd.game.base.util.LogLevel;
import com.zyd.game.base.util.LogSink;
import com.zyd.game.rpc.peer.PeerCallClient;
import com.zyd.game.rpc.peer.PeerCallReply;
import com.zyd.game.rpc.peer.PeerResult;
import com.zyd.game.rpc.peer.PeerStatus;
import io.grpc.StatusRuntimeException;
import org.junit.After;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

/**
 * <b>游戏服作为互调服务端的端到端</b>：真 gRPC loopback（端口 {@code 0} 由系统分配）。
 *
 * <p><b>为什么用真 loopback</b>：这一层的价值是「对端按操作名调进来、拿到结论」，中间隔着 gRPC 的帧、
 * marshaller、状态映射与端口绑定。只测 {@link PeerOperations} 证明不了「挂上去了」，只测配置
 * 证明不了「真的在监听」。
 *
 * <p><b>六条断言对应六个会被踩到的边界</b>：
 * <ul>
 *   <li>未配置时什么都不起（默认关闭）；</li>
 *   <li>已登记的操作能调通，负载原样带回；</li>
 *   <li>诊断操作列出<b>实际生效</b>的操作与<b>实际</b>端口（配 {@code 0} 时端口由系统给）；</li>
 *   <li>没登记的操作回 {@code UNSUPPORTED}（不是 {@code FAILED}，也不是超时）；</li>
 *   <li>服务启动后再登记必须抛（登记成功但永远不分发，是最难查的形态）；</li>
 *   <li>关闭之后端口不再接受调用，且操作表解封（允许重启后重新登记）。</li>
 * </ul>
 */
public class PeerServiceTest {

    private static final String OP = "test.peer.echo";

    private static final String OTHER = "test.peer.other";

    private static final long DEADLINE_MS = 3_000L;

    private final RecordingSink logs = new RecordingSink();

    private final String previousProperty = System.getProperty(PeerServiceConfig.CONFIG_PATH_PROPERTY);

    private PeerService service;

    @After
    public void tearDown() {
        if (service != null) {
            service.close();
            service = null;
        }
        PeerOperations.unseal();
        PeerOperations.unregister(OP);
        PeerOperations.unregister(OTHER);
        if (previousProperty == null) {
            System.clearProperty(PeerServiceConfig.CONFIG_PATH_PROPERTY);
        } else {
            System.setProperty(PeerServiceConfig.CONFIG_PATH_PROPERTY, previousProperty);
        }
    }

    @Test
    public void shouldStartOnTheDefaultPortWhenNotConfigured() {
        System.clearProperty(PeerServiceConfig.CONFIG_PATH_PROPERTY);

        // 默认启用：不配端口就监听默认端口（端口可能被占用，所以只断言「配了值」而非真起服务）。
        PeerServiceConfig config = PeerServiceConfig.loadConfigured().orElse(null);
        assertNotNull("默认启用：没配也应该有配置", config);
        assertEquals(PeerServiceConfig.DEFAULT_LISTEN_PORT, config.listenPort());
    }

    @Test
    public void shouldServeARegisteredOperation() {
        registerEcho();
        service = PeerService.start(new PeerServiceConfig(0), logs);
        byte[] payload = "hello".getBytes(StandardCharsets.UTF_8);

        PeerCallReply reply = call(OP, payload);

        assertEquals("已登记的操作必须调通，实际：" + reply.message(), PeerStatus.OK, reply.status());
        assertArrayEquals("负载必须原样带回", payload, reply.payload());
        assertTrue("启动要有服务级日志", logs.events().contains(PeerService.EVENT_STARTED));
        assertTrue("登记之后操作表必须被 seal", PeerOperations.sealed());
    }

    @Test
    public void diagnosticOperationShouldListWhatIsActuallyServed() {
        registerEcho();
        service = PeerService.start(new PeerServiceConfig(0), logs);

        PeerCallReply reply = call(PeerOperations.OPERATION_INFO, new byte[0]);

        assertEquals(PeerStatus.OK, reply.status());
        String text = new String(reply.payload(), StandardCharsets.UTF_8);
        assertTrue("要列出实际生效的操作，实际：" + text,
                text.contains("operations=") && text.contains(OP)
                        && text.contains(PeerOperations.OPERATION_INFO));
        assertTrue("要报实际端口（配置 0 时由系统分配），实际：" + text,
                text.contains("port=" + service.port()));
    }

    @Test
    public void unknownOperationShouldBeUnsupported() {
        registerEcho();
        service = PeerService.start(new PeerServiceConfig(0), logs);

        PeerCallReply reply = call("no_such_op", new byte[0]);

        assertEquals("没登记的操作要回 UNSUPPORTED（部署缺件 / 名字拼错），不能折成 FAILED",
                PeerStatus.UNSUPPORTED, reply.status());
        assertTrue("消息里要列出已知操作，实际：" + reply.message(), reply.message().contains(OP));
    }

    @Test
    public void lateRegistrationShouldFailLoudly() {
        registerEcho();
        service = PeerService.start(new PeerServiceConfig(0), logs);

        try {
            PeerOperations.register(OTHER, call -> PeerResult.of(new byte[0]));
            fail("服务启动后再登记必须抛：登记成功但永远不会被分发");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("重启"));
        }
    }

    @Test
    public void closeShouldStopAcceptingAndUnsealTheTable() {
        registerEcho();
        service = PeerService.start(new PeerServiceConfig(0), logs);
        int port = service.port();

        service.close();
        service.close();

        assertEquals("close 可重复调用，但停止日志只该有一条", 1, logs.count(PeerService.EVENT_STOPPED));
        assertFalse("关闭之后必须解封（允许重启后重新登记）", PeerOperations.sealed());
        PeerOperations.register(OTHER, call -> PeerResult.of(new byte[0]));

        try (PeerCallClient client = PeerCallClient.connect("127.0.0.1", port, DEADLINE_MS)) {
            client.call(OP, Map.of(), new byte[0]);
            fail("关闭之后端口不该再接受调用（对端应当看到 UNAVAILABLE）");
        } catch (StatusRuntimeException expected) {
            // 传输故障：「没拿到结论」。
        }
    }

    // ------------------------------------------------------------------ 测试样例

    private static void registerEcho() {
        PeerOperations.register(OP, call -> PeerResult.of(call.payload()));
    }

    private PeerCallReply call(String operation, byte[] payload) {
        try (PeerCallClient client = PeerCallClient.connect("127.0.0.1", service.port(), DEADLINE_MS)) {
            return client.call(operation, Map.of(), payload);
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
