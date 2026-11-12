package com.zyd.game.rpc.peer.contract;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.zyd.game.rpc.core.RpcServer;
import com.zyd.game.rpc.peer.PeerCallClient;
import com.zyd.game.rpc.peer.PeerCallHandler;
import com.zyd.game.rpc.peer.PeerCallRejectedException;
import com.zyd.game.rpc.peer.PeerCallServer;
import com.zyd.game.rpc.peer.PeerStatus;

/**
 * <b>契约层的真实 loopback 端到端</b>：调用方拿到的对象实现了契约接口，服务端是同一个接口的另一份实现。
 *
 * <p><b>它证明的是「接口即协议」这件事真的成立</b>：调用方代码里没有操作名字符串、没有编解码调用、
 * 没有状态判断 —— 只有 {@code remote.add(1, 2)}。如果哪天有人把操作名或状态映射写回业务类，
 * 这些用例仍然会绿（它们只看结果），所以另有一条用例专门钉「代理不发网络请求给 Object 方法」。
 *
 * <p><b>六条断言对应六个会被踩到的边界</b>：类型化往返（含 {@code void}）/ 处理器异常折成
 * {@code FAILED} / 业务拒绝保留原因码 / 未注册操作回 {@code UNSUPPORTED} /
 * {@code toString}/{@code equals}/{@code hashCode} 不发 RPC / codec 与契约不匹配时创建即抛。
 */
public class PeerContractEndToEndTest {

    private static final long DEADLINE_MS = 3_000L;

    private RpcServer server;

    private PeerCallClient client;

    private CalculatorCodec.Impl impl;

    @Before
    public void startAll() {
        impl = new CalculatorCodec.Impl();
        Map<String, PeerCallHandler> handlers = PeerBindings.bind(CalculatorContract.class, impl,
                CalculatorCodec.ALL);
        server = RpcServer.start(0, new PeerCallServer(handlers).bind());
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
    public void shouldRoundTripTypedValues() {
        CalculatorContract remote = remote();

        assertEquals("多参数 + 返回值", 3, remote.add(1, 2));
        assertEquals("字符串往返", "echo:hi", remote.echo("hi"));
        remote.reset();

        assertEquals("void 方法也必须真的执行到服务端", 1, impl.resets());
    }

    @Test
    public void shouldMapAHandlerExceptionToRemoteException() {
        try {
            remote().boom();
            fail("处理器抛异常必须让调用方拿到失败结论，而不是一个默认返回值");
        } catch (PeerRemoteException expected) {
            assertEquals(PeerStatus.FAILED, expected.status());
            assertTrue("消息里要带对端给的原因，实际：" + expected.getMessage(),
                    expected.getMessage().contains("业务失败"));
        }
    }

    @Test
    public void shouldKeepTheReasonCodeOfARejection() {
        try {
            remote().rejected();
            fail("业务拒绝必须抛出，不能当成成功");
        } catch (PeerCallRejectedException expected) {
            assertEquals("原因码必须原样带回（调用方据此决定动作）", "NO_ROUTE", expected.reason());
            assertTrue(expected.getMessage().contains("被排除"));
        }
    }

    @Test
    public void shouldReportUnsupportedWhenTheOperationIsNotServed() {
        try (RpcServer empty = RpcServer.start(0, new PeerCallServer(Map.of()).bind());
             PeerCallClient other = PeerCallClient.connect("127.0.0.1", empty.port(), DEADLINE_MS)) {
            CalculatorContract remote = PeerRemotes.remote(CalculatorContract.class, other, CalculatorCodec.ALL);

            remote.add(1, 2);
            fail("对端没注册这个操作时必须抛（部署缺件），不能当成成功");
        } catch (PeerRemoteException expected) {
            assertEquals(PeerStatus.UNSUPPORTED, expected.status());
        }
    }

    @Test
    public void objectMethodsShouldNotSendNetworkCalls() {
        CalculatorContract remote = remote();

        assertTrue("toString 要能看出这是远端实现，实际：" + remote, remote.toString().contains("Remote("));
        assertTrue("同一个代理 equals 自己", remote.equals(remote));
        assertEquals("hashCode 稳定", remote.hashCode(), remote.hashCode());
        assertEquals("这些调用不该碰到服务端", 0, impl.resets());
    }

    @Test
    public void shouldRejectMismatchedCodecsAtCreationAndBinding() {
        try {
            PeerRemotes.remote(CalculatorContract.class, client, Map.of());
            fail("少 codec 必须在创建时就抛（否则那个方法永远调不通）");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("缺少 codec"));
        }

        Map<String, PeerMethodCodec> extra = new LinkedHashMap<>(CalculatorCodec.ALL);
        extra.put("ad", CalculatorCodec.ALL.get("add"));
        try {
            PeerRemotes.remote(CalculatorContract.class, client, extra);
            fail("多出来的 codec 通常是方法名拼错，必须抛");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("不存在"));
        }

        try {
            PeerBindings.bind(CalculatorContract.class, impl, Map.of());
            fail("服务端少 codec 同样必须抛");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("缺少 codec"));
        }
    }

    private CalculatorContract remote() {
        return PeerRemotes.remote(CalculatorContract.class, client, CalculatorCodec.ALL);
    }
}
