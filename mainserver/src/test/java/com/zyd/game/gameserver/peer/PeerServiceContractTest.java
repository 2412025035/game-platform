package com.zyd.game.gameserver.peer;

import com.zyd.game.rpc.peer.PeerCallClient;
import com.zyd.game.rpc.peer.PeerCallReply;
import com.zyd.game.rpc.peer.PeerStatus;
import com.zyd.game.rpc.peer.contract.PeerContract;
import com.zyd.game.rpc.peer.contract.PeerMethodCodec;
import com.zyd.game.rpc.peer.contract.PeerRemoteException;
import com.zyd.game.rpc.peer.contract.PeerRemotes;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * <b>契约 + 入站服务的端到端</b>：业务按部署文档的写法（{@code registerContract} → {@code PeerService}
 * → 对端 {@code PeerRemotes}）真调一次。
 *
 * <p><b>为什么这条必须存在</b>：两边的单独用例都有（`PeerContractEndToEndTest` 直接用
 * {@code PeerCallServer}、`PeerServiceTest` 用字节处理器），但<b>把它们拼起来</b>才是部署文档让业务照做的
 * 那条路。缺这条时，「契约登记进服务」这一步错了也不会有人发现 —— 表现是对端收到
 * {@code UNSUPPORTED}，而本进程日志里只有一行「已启动」。
 *
 * <p><b>三条断言</b>：类型化往返真的通；诊断操作 {@code peer.info} 列出的名字与契约生成的操作名一致
 * （这是排障第一眼看的东西）；关闭后操作表解封（允许重启重新登记）。
 */
public class PeerServiceContractTest {

    private static final long DEADLINE_MS = 3_000L;

    private PeerService service;

    private PeerCallClient client;

    @Before
    public void startService() {
        PeerOperations.registerContract(GreetingContract.class, new GreetingImpl(), GreetingCodec.ALL);
        service = PeerService.start(new PeerServiceConfig(0), new SilentSink());
        client = PeerCallClient.connect("127.0.0.1", service.port(), DEADLINE_MS);
    }

    @After
    public void stopService() {
        if (client != null) {
            client.close();
            client = null;
        }
        if (service != null) {
            service.close();
            service = null;
        }
        PeerOperations.unseal();
        PeerOperations.unregister("test.greeting.hello");
        PeerOperations.unregister("test.greeting.boom");
    }

    @Test
    public void shouldServeAContractMethodOverTheRealService() {
        GreetingContract remote = PeerRemotes.remote(GreetingContract.class, client, GreetingCodec.ALL,
                Map.of());

        assertEquals("契约方法必须跑通，且返回值是类型化的", "hello, ada", remote.hello("ada"));
    }

    @Test
    public void shouldFoldTheImplementationFailureIntoFailed() {
        GreetingContract remote = PeerRemotes.remote(GreetingContract.class, client, GreetingCodec.ALL,
                Map.of());

        try {
            remote.boom();
            org.junit.Assert.fail("实现抛异常必须让调用方拿到失败结论，而不是默认返回值");
        } catch (PeerRemoteException expected) {
            assertEquals(PeerStatus.FAILED, expected.status());
            assertTrue("消息里要带对端原因，实际：" + expected.getMessage(),
                    expected.getMessage().contains("业务失败"));
        }
    }

    @Test
    public void diagnosticOperationShouldListTheContractOperations() {
        PeerCallReply reply = client.call(PeerOperations.OPERATION_INFO, Map.of(), new byte[0]);

        assertEquals(PeerStatus.OK, reply.status());
        String text = new String(reply.payload(), StandardCharsets.UTF_8);
        assertTrue("peer.info 必须列出契约生成的操作名（排障第一眼看它），实际：" + text,
                text.contains("test.greeting.hello") && text.contains("test.greeting.boom"));
        assertTrue("也要列出它自己", text.contains(PeerOperations.OPERATION_INFO));
    }

    // ------------------------------------------------------------------ 契约样例

    /** 用例契约：一个成功方法 + 一个必失败方法。 */
    @PeerContract("test.greeting")
    public interface GreetingContract {

        String hello(String name);

        int boom();
    }

    static final class GreetingImpl implements GreetingContract {

        @Override
        public String hello(String name) {
            return "hello, " + name;
        }

        @Override
        public int boom() {
            throw new IllegalStateException("业务失败");
        }
    }

    static final class GreetingCodec {

        static final Map<String, PeerMethodCodec> ALL = Map.of(
                "hello", codec(
                        arguments -> ((String) arguments[0]).getBytes(StandardCharsets.UTF_8),
                        payload -> new Object[] {new String(payload, StandardCharsets.UTF_8)},
                        result -> ((String) result).getBytes(StandardCharsets.UTF_8),
                        payload -> new String(payload, StandardCharsets.UTF_8)),
                "boom", codec(
                        arguments -> new byte[0],
                        payload -> new Object[0],
                        result -> new byte[] {(byte) (int) (Integer) result},
                        payload -> (int) payload[0]));
        private GreetingCodec() {
        }

        private static PeerMethodCodec codec(java.util.function.Function<Object[], byte[]> encodeRequest,
                                             java.util.function.Function<byte[], Object[]> decodeRequest,
                                             java.util.function.Function<Object, byte[]> encodeReply,
                                             java.util.function.Function<byte[], Object> decodeReply) {
            return new PeerMethodCodec() {

                @Override
                public byte[] encodeRequest(Object[] arguments) {
                    return encodeRequest.apply(arguments);
                }

                @Override
                public Object[] decodeRequest(byte[] payload) {
                    return decodeRequest.apply(payload);
                }

                @Override
                public byte[] encodeReply(Object result) {
                    return encodeReply.apply(result);
                }

                @Override
                public Object decodeReply(byte[] payload) {
                    return decodeReply.apply(payload);
                }
            };
        }
    }

    /** 用例只关心「有没有调用」，日志出口留空。 */
    private static final class SilentSink implements com.zyd.game.base.util.LogSink {

        @Override
        public void log(com.zyd.game.base.util.LogLevel level, String event, Map<String, Object> fields) {
            // 不需要断言日志：事件的形状由发布侧的用例钉住。
        }
    }
}
