package com.zyd.game.rpc.crossserver;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.zyd.game.base.util.LogLevel;
import com.zyd.game.base.util.LogSink;
import com.zyd.game.misc.warzone.WarZoneRef;
import com.zyd.game.misc.warzone.WarZoneSnapshot;
import com.zyd.game.rpc.core.RpcServer;
import com.zyd.game.rpc.crossserver.CrossServerClient.Reply;
import com.zyd.game.rpc.crossserver.CrossServerClient.Status;
import com.zyd.game.rpc.peer.PeerCallServer;
import com.zyd.game.rpc.warzone.consumer.WarZoneCrossServerModule;

/**
 * 跨服调用的<b>真实 loopback 端到端</b>：mainserver 客户端 → 跨服服务端 → 路由 → 处理器。
 *
 * <p><b>为什么必须走真传输</b>：这条链上真正容易坏的是「动态描述符 + 动态消息 + 状态枚举 + 字节负载」
 * 这一段 —— 只测处理器或只测路由都会漏掉它（编解码错了的表现是「字段永远是默认值」，不报错）。
 *
 * <p><b>六条断言对应六种结论</b>：成功 / 版本不符 / 无归属 / 未注册 / 处理器失败 / 用途不符。
 * 这六种在调用方那里的处置完全不同（重试、改配置、拒绝、部署、告警、改部署），
 * 折成一种就会让人做错动作。
 */
public class CrossServerEndToEndTest {

    private static final long DEADLINE_MS = 5_000L;

    private static final String PURPOSE = CrossServerTestFixtures.PURPOSE;

    private RpcServer queryServer;

    private WarZoneCrossServerModule warzone;

    private RpcServer crossServer;

    private CrossServerClient client;

    private final RecordingSink sink = new RecordingSink();

    private final List<Integer> handledZones = Collections.synchronizedList(new ArrayList<>());

    @Before
    public void startAll() {
        long now = System.currentTimeMillis();
        WarZoneSnapshot snapshot = CrossServerTestFixtures.snapshot(now);
        queryServer = CrossServerTestFixtures.startQueryServer(snapshot);
        warzone = WarZoneCrossServerModule.pin(new WarZoneCrossServerModule.Config(PURPOSE, "127.0.0.1",
                queryServer.port(), 1L, DEADLINE_MS), sink);
        Map<String, CrossServerHandler> handlers = Map.of(
                "echo", call -> {
                    handledZones.add(Integer.parseInt(
                            call.requestContext().get(WarZoneCrossServerRouter.CONTEXT_ZONE_ID)));
                    return call.payload();
                },
                "route", call -> {
                    // 处理器拿的是「已经算好的路由」：分片号在 Call 上，领域对象在 attachment 里。
                    WarZoneRef ref = (WarZoneRef) call.route().attachment();
                    return (call.shardId() + "|" + ref.periodKey()).getBytes(StandardCharsets.UTF_8);
                },
                "boom", call -> {
                    throw new IllegalStateException("业务失败");
                });
        crossServer = RpcServer.start(0, new PeerCallServer(
                CrossServerRouting.wrap(new WarZoneCrossServerRouter(warzone), handlers)).bind());
        client = CrossServerClient.connect("127.0.0.1", crossServer.port(), DEADLINE_MS);
    }

    @After
    public void stopAll() {
        if (client != null) {
            client.close();
        }
        if (crossServer != null) {
            crossServer.close();
        }
        if (warzone != null) {
            warzone.close();
        }
        if (queryServer != null) {
            queryServer.close();
        }
    }

    @Test
    public void shouldRouteAndDispatchToHandler() {
        byte[] payload = "hello".getBytes(StandardCharsets.UTF_8);

        Reply reply = client.call(PURPOSE, 1L, 1, "echo", payload);

        assertEquals("处理器必须成功，实际：" + reply.message(), Status.OK, reply.status());
        assertArrayEquals("负载必须原样带回", payload, reply.payload());
        assertEquals("必须带回服务端实际使用的版本", 1L, reply.snapshotVersion());
        assertEquals("必须带回路由到的组", 0, reply.groupIndex());
        assertEquals("处理器必须收到发起方的服", List.of(1), handledZones);
    }

    @Test
    public void shouldHandTheRoutedWarZoneToTheHandler() {
        Reply reply = client.call(PURPOSE, 1L, 2, "route");

        assertEquals(Status.OK, reply.status());
        assertEquals("处理器必须拿到已算好的路由（它不该再自己算一遍）", "0|" + CrossServerTestFixtures.PERIOD,
                new String(reply.payload(), StandardCharsets.UTF_8));
    }

    @Test
    public void shouldRejectVersionMismatchWithoutFollowing() {
        Reply reply = client.call(PURPOSE, 2L, 1, "echo");

        assertEquals("版本不符必须拒绝，不能自动跟随", Status.VERSION_MISMATCH, reply.status());
        assertEquals("要带回服务端钉死的版本，调用方才知道自己钉错了", 1L, reply.snapshotVersion());
        assertEquals("没有路由就不该有组号", -1, reply.groupIndex());
        assertTrue("消息里要同时有两个版本号，实际：" + reply.message(),
                reply.message().contains("2") && reply.message().contains("1"));
        assertTrue("版本不符时不该调用处理器", handledZones.isEmpty());
    }

    @Test
    public void shouldReturnNoRouteForAnExcludedZone() {
        Reply reply = client.call(PURPOSE, 1L, 9, "echo");

        assertEquals("被排除是合法结果，不是错误", Status.NO_ROUTE, reply.status());
        assertEquals(-1, reply.groupIndex());
        assertTrue("被排除时不该调用处理器", handledZones.isEmpty());
    }

    @Test
    public void shouldReturnUnsupportedForAnUnknownOperation() {
        Reply reply = client.call(PURPOSE, 1L, 1, "no_such_op");

        assertEquals(Status.UNSUPPORTED, reply.status());
        assertTrue("消息里要列出已知操作（否则查不出是拼错还是没部署），实际：" + reply.message(),
                reply.message().contains("echo"));
    }

    @Test
    public void shouldReturnFailedWhenTheHandlerThrows() {
        Reply reply = client.call(PURPOSE, 1L, 1, "boom");

        assertEquals(Status.FAILED, reply.status());
        assertTrue("消息里要带原因，实际：" + reply.message(), reply.message().contains("业务失败"));
        assertFalse("失败时不该带负载（免得调用方把半截数据当结果）", reply.payload().length > 0);
    }

    @Test
    public void shouldRejectAPurposeTheProcessDoesNotServe() {
        Reply reply = client.call("other", 1L, 1, "echo");

        assertEquals(Status.INVALID_ARGUMENT, reply.status());
        assertTrue("消息里要说清本进程服务哪个用途，实际：" + reply.message(), reply.message().contains(PURPOSE));
    }

    @Test
    public void shouldTreatZeroVersionAsDiagnostic() {
        Reply reply = client.call(PURPOSE, 0L, 1, "echo");

        assertEquals("0 = 不校验（只用于诊断）", Status.OK, reply.status());
        assertEquals(1L, reply.snapshotVersion());
    }

    private static final class RecordingSink implements LogSink {

        private final List<String> events = Collections.synchronizedList(new ArrayList<>());

        @Override
        public void log(LogLevel level, String event, Map<String, Object> fields) {
            events.add(event);
        }
    }
}
