package com.zyd.game.rpc.crossserver;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.zyd.game.rpc.core.RpcServer;
import com.zyd.game.rpc.peer.PeerCall;
import com.zyd.game.rpc.peer.PeerCallClient;
import com.zyd.game.rpc.peer.PeerCallHandler;
import com.zyd.game.rpc.peer.PeerCallRejectedException;
import com.zyd.game.rpc.peer.PeerCallReply;
import com.zyd.game.rpc.peer.PeerCallServer;
import com.zyd.game.rpc.peer.PeerStatus;

/**
 * <b>路由规则可插拔</b>：同一份通用互调协议（{@code peer.proto} + {@link PeerCallServer}），
 * 换一个 {@link CrossServerRouter} 就换成另一套「按什么分组」的规则。
 *
 * <p><b>为什么这条用例值得写</b>：用户 2026-11-09 的口径是「跨服调用是一种模式，不是一份写死的协议」——
 * 战区只是当前的规则之一，将来可能按渠道 / 战场 / 自定义键。如果把「按战区」写进协议或分发代码，
 * 每加一种规则都要改协议；这条用例用<b>与战区无关的</b> {@link ShardRouter}（按 {@code shard}
 * 上下文键路由）跑通完整链路，证明「换规则不改协议、不改业务处理器」。
 *
 * <p><b>为什么走真 loopback</b>：要证明的是「协议没变」—— 只测 {@link CrossServerRouting#wrap}
 * 的话，编解码与状态映射那一段（最容易坏）根本没跑。这里从 {@link PeerCallClient} 发、经
 * {@link PeerCallServer} 分发、过路由、到处理器，再原路返回。
 *
 * <p><b>四种结论各一条</b>：成功（含回填元信息）/ 路由拒绝（原因码原样带回）/ 拒绝时处理器不被调用 /
 * 未注册的操作（{@code UNSUPPORTED}）；另加一条处理器抛异常折成 {@code FAILED}。
 */
public class CrossServerRoutingTest {

    private static final long DEADLINE_MS = 5_000L;

    private static final String KEY_SHARD = "shard";

    private RpcServer server;

    private PeerCallClient client;

    private final AtomicInteger handled = new AtomicInteger();

    @Before
    public void startAll() {
        Map<String, CrossServerHandler> handlers = new LinkedHashMap<>();
        handlers.put("echo", call -> {
            handled.incrementAndGet();
            return (call.shardId() + "|" + call.route().context().get("shard_key") + "|"
                    + call.route().attachment()).getBytes(StandardCharsets.UTF_8);
        });
        handlers.put("boom", call -> {
            handled.incrementAndGet();
            throw new IllegalStateException("业务失败");
        });
        Map<String, PeerCallHandler> wrapped = CrossServerRouting.wrap(new ShardRouter(), handlers);
        server = RpcServer.start(0, new PeerCallServer(wrapped).bind());
        client = PeerCallClient.connect("127.0.0.1", server.port(), DEADLINE_MS);
    }

    @After
    public void stopAll() {
        if (client != null) {
            client.close();
        }
        if (server != null) {
            server.close();
        }
    }

    @Test
    public void shouldRouteByAnotherKeyWithoutChangingTheProtocol() {
        PeerCallReply reply = client.call("echo", Map.of(KEY_SHARD, "42"), new byte[0]);

        assertEquals("换了路由规则，协议与处理器都不该改，实际：" + reply.message(), PeerStatus.OK,
                reply.status());
        assertEquals("处理器必须拿到路由算好的分片号与附加对象",
                "42|42|attachment-42", new String(reply.payload(), StandardCharsets.UTF_8));
        assertEquals("路由回填的元信息必须原样出现在响应的 context 里", "42", reply.context("shard_key"));
        assertEquals("处理器只该被调用一次", 1, handled.get());
    }

    @Test
    public void shouldReturnTheReasonCodeWhenTheRouterRejects() {
        PeerCallReply reply = client.call("echo", Map.of(), new byte[0]);

        assertEquals(PeerStatus.REJECTED, reply.status());
        assertEquals("原因码必须原样带回（调用方据此决定动作）", "NO_ROUTE", reply.reason());
        assertTrue("消息要说清缺哪个上下文，实际：" + reply.message(), reply.message().contains(KEY_SHARD));
        assertEquals("被拒绝时不能调用处理器", 0, handled.get());
    }

    @Test
    public void shouldTreatANonNumericShardAsInvalidArgument() {
        PeerCallReply reply = client.call("echo", Map.of(KEY_SHARD, "abc"), new byte[0]);

        assertEquals(PeerStatus.REJECTED, reply.status());
        assertEquals("INVALID_ARGUMENT", reply.reason());
        assertEquals(0, handled.get());
    }

    @Test
    public void shouldStillReportUnsupportedForAnUnknownOperation() {
        PeerCallReply reply = client.call("no_such_op", Map.of(KEY_SHARD, "1"), new byte[0]);

        assertEquals(PeerStatus.UNSUPPORTED, reply.status());
        assertTrue("消息里要列出已知操作，实际：" + reply.message(), reply.message().contains("echo"));
        assertEquals("未注册的操作连路由都不该走到", 0, handled.get());
    }

    @Test
    public void shouldFoldHandlerFailuresIntoFailed() {
        PeerCallReply reply = client.call("boom", Map.of(KEY_SHARD, "1"), new byte[0]);

        assertEquals(PeerStatus.FAILED, reply.status());
        assertTrue("消息里要带原因，实际：" + reply.message(), reply.message().contains("业务失败"));
    }

    /**
     * 与战区无关的路由规则：只按 {@code shard} 上下文键分组。
     *
     * <p>它存在的意义是「证明规则可替换」—— 如果哪天有人把战区逻辑写回通用层（例如在
     * {@link PeerCallServer} 里校验 {@code purpose} / {@code zone_id}），这条用例会因为缺那两个键而红。
     */
    private static final class ShardRouter implements CrossServerRouter {

        @Override
        public Route route(PeerCall call) {
            String shard = call.context(KEY_SHARD);
            if (shard == null || shard.isBlank()) {
                throw new PeerCallRejectedException("NO_ROUTE",
                        "缺少 context「" + KEY_SHARD + "」：本规则按分片号路由");
            }
            int shardId;
            try {
                shardId = Integer.parseInt(shard.trim());
            } catch (NumberFormatException e) {
                throw new PeerCallRejectedException("INVALID_ARGUMENT",
                        "context 里的 " + KEY_SHARD + " 不是整数：「" + shard + "」");
            }
            return new Route(shardId, Map.of("shard_key", Integer.toString(shardId)),
                    "attachment-" + shardId);
        }
    }
}
