package com.zyd.game.rpc.crossserver;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.zyd.game.rpc.core.RpcServer;
import com.zyd.game.rpc.peer.PeerCall;
import com.zyd.game.rpc.peer.PeerCallClient;
import com.zyd.game.rpc.peer.PeerCallRejectedException;
import com.zyd.game.rpc.peer.PeerCallServer;
import com.zyd.game.rpc.peer.PeerStatus;
import com.zyd.game.rpc.peer.contract.PeerMethodCodec;
import com.zyd.game.rpc.peer.contract.PeerRemoteException;
import com.zyd.game.rpc.peer.contract.PeerRemotes;

/**
 * <b>契约 + 路由 + 跨服进程的端到端</b>：真 gRPC loopback，两侧都不写操作名字符串。
 *
 * <p><b>为什么这条链值得单独钉</b>：跨服是业务处理器的主战场。如果契约只能用在普通互调上，
 * 业务到了跨服就得退回「解负载 → 调方法 → 编返回值」的字节层，用户的「接口即协议」就只落了一半。
 *
 * <p><b>四条断言对应四个边界</b>：路由先于业务执行（且业务能跑通）/ 实现的拒绝保留原因码 /
 * 实现抛异常折成 {@code FAILED} / 路由拒绝时业务根本不被调用。
 */
public class CrossServerContractsTest {

    private static final long DEADLINE_MS = 3_000L;

    private static final String KEY_SHARD = "shard";

    private RpcServer server;

    private PeerCallClient client;

    private final AtomicReference<PeerCall> routed = new AtomicReference<>();

    private CrossCalcCodec.Impl impl;

    @Before
    public void startAll() {
        impl = new CrossCalcCodec.Impl();
        Map<String, CrossServerHandler> handlers = CrossServerContracts.adapt(CrossCalcContract.class,
                impl, CrossCalcCodec.ALL);
        server = RpcServer.start(0, new PeerCallServer(
                CrossServerRouting.wrap(new RecordingRouter(), handlers)).bind());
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
    public void shouldRouteAndExecuteThroughTheContract() {
        assertEquals("契约方法必须跑通，且结果是类型化的", 5, remote(Map.of(KEY_SHARD, "3")).add(2, 3));
        assertEquals("路由必须先被问到（它决定由哪个分片处理）", "3",
                routed.get().context(KEY_SHARD));
        assertEquals("业务实现只该被执行一次", 1, impl.adds());
    }

    @Test
    public void shouldKeepTheReasonCodeOfARejection() {
        try {
            remote(Map.of(KEY_SHARD, "1")).rejected();
            fail("业务拒绝必须抛出，不能当成成功");
        } catch (PeerCallRejectedException expected) {
            assertEquals("原因码必须原样带回", "NO_ROUTE", expected.reason());
        }
    }

    @Test
    public void shouldFoldAnImplementationFailureIntoFailed() {
        try {
            remote(Map.of(KEY_SHARD, "1")).boom();
            fail("实现抛异常必须让调用方拿到失败结论");
        } catch (PeerRemoteException expected) {
            assertEquals(PeerStatus.FAILED, expected.status());
            assertTrue("消息里要带对端原因，实际：" + expected.getMessage(),
                    expected.getMessage().contains("业务失败"));
        }
    }

    @Test
    public void shouldRejectWhenTheRouterRejects() {
        try {
            remote(Map.of()).add(1, 2);
            fail("路由拒绝时必须抛（业务不该被执行）");
        } catch (PeerCallRejectedException expected) {
            assertEquals("NO_ROUTE", expected.reason());
            assertEquals("路由拒绝时业务不该被执行", 0, impl.adds());
        }
    }

    @Test
    public void shouldValidateCodecsWhenAdapting() {
        try {
            CrossServerContracts.adapt(CrossCalcContract.class, new CrossCalcCodec.Impl(), Map.of());
            fail("少 codec 必须在适配时就抛（否则那个操作永远调不通）");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("缺少 codec"));
        }

        Map<String, PeerMethodCodec> extra = new java.util.LinkedHashMap<>(CrossCalcCodec.ALL);
        extra.put("addd", CrossCalcCodec.ALL.get("add"));
        try {
            CrossServerContracts.adapt(CrossCalcContract.class, new CrossCalcCodec.Impl(), extra);
            fail("多出来的 codec 通常是方法名拼错，必须抛");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("不存在"));
        }
    }

    private CrossCalcContract remote(Map<String, String> context) {
        return PeerRemotes.remote(CrossCalcContract.class, client, CrossCalcCodec.ALL, context);
    }

    /** 记录被问到的请求，并只按 {@code shard} 上下文分组。 */
    private final class RecordingRouter implements CrossServerRouter {

        @Override
        public Route route(PeerCall call) {
            routed.set(call);
            String shard = call.context(KEY_SHARD);
            if (shard == null || shard.isBlank()) {
                throw new PeerCallRejectedException("NO_ROUTE", "缺少 context「" + KEY_SHARD + "」");
            }
            return new Route(Integer.parseInt(shard), Map.of("group_index", shard), null);
        }
    }
}
