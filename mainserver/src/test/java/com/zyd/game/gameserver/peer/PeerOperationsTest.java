package com.zyd.game.gameserver.peer;

import com.zyd.game.rpc.peer.PeerResult;
import com.zyd.game.rpc.peer.contract.PeerContract;
import com.zyd.game.rpc.peer.contract.PeerMethodCodec;
import org.junit.After;
import org.junit.Test;

import java.util.Map;

import static org.junit.Assert.*;

/**
 * {@link PeerOperations} 的登记契约：同名拒绝、保留名拒绝、<b>启动后不许再登记</b>、注销只在开放期生效。
 *
 * <p><b>为什么这几条值得测</b>：三种错都<b>不报错</b>——同名操作里谁生效取决于登记顺序（症状是
 * 「A 的调用进了 B 的处理器」）；启动后登记的操作永远不会被分发（对端只看到 {@code UNSUPPORTED}，
 * 与「根本没写」一样）；覆盖 {@code peer.info} 会让排障命令开始撒谎。
 * 三种都要到联调才发现，这里各一条用例就能钉住。
 */
public class PeerOperationsTest {

    private static final String OP = "test.peer.op";

    private static final String OTHER = "test.peer.other";

    @After
    public void clearRegistry() {
        PeerOperations.unseal();
        PeerOperations.unregister(OP);
        PeerOperations.unregister(OTHER);
        PeerOperations.unregister("test.local.ping");
        PeerOperations.unregister("test.local.echo");
    }

    @Test
    public void shouldRegisterAndExposeInSnapshot() {
        PeerOperations.register(OP, call -> PeerResult.of(call.payload()));

        assertNotNull("登记之后必须出现在快照里（PeerService 就是按快照起服务的）",
                PeerOperations.snapshot().get(OP));
        assertTrue(PeerOperations.snapshot().containsKey(OP));
    }

    @Test
    public void shouldRejectADuplicateName() {
        PeerOperations.register(OP, call -> PeerResult.of(call.payload()));

        try {
            PeerOperations.register(OP, call -> PeerResult.of(new byte[0]));
            fail("同名操作必须拒绝：两个实现只有一个生效，而生效的是哪个取决于登记顺序");
        } catch (IllegalStateException expected) {
            assertTrue("报错要回显冲突的名字，实际：" + expected.getMessage(),
                    expected.getMessage().contains(OP));
        }
    }

    @Test
    public void shouldRejectTheReservedDiagnosticName() {
        try {
            PeerOperations.register(PeerOperations.OPERATION_INFO, call -> PeerResult.of(new byte[0]));
            fail("保留名必须拒绝：覆盖它会让「本进程注册了什么」这个命令开始撒谎");
        } catch (IllegalArgumentException expected) {
            assertTrue("报错要说明这是保留名，实际：" + expected.getMessage(),
                    expected.getMessage().contains(PeerOperations.OPERATION_INFO));
        }
    }

    @Test
    public void shouldRejectABlankName() {
        try {
            PeerOperations.register("  ", call -> PeerResult.of(new byte[0]));
            fail("空名字必须拒绝：对端就是按名字找处理器的");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("不能为空"));
        }
    }

    @Test
    public void shouldRejectRegistrationAndUnregistrationWhileSealed() {
        PeerOperations.register(OP, call -> PeerResult.of(call.payload()));
        PeerOperations.seal();

        try {
            PeerOperations.register(OTHER, call -> PeerResult.of(new byte[0]));
            fail("服务启动后再登记必须抛：登记成功但永远不会被分发，是最难查的形态");
        } catch (IllegalStateException expected) {
            assertTrue("报错要说清「操作表已固定」并给出出路，实际：" + expected.getMessage(),
                    expected.getMessage().contains("重启"));
        }
        assertFalse("运行期间不允许注销（同样会「成功但没效果」）", PeerOperations.unregister(OP));
        assertTrue("注销被拒绝时，已登记的操作必须还在", PeerOperations.snapshot().containsKey(OP));
    }

    @Test
    public void shouldRegisterAWholeContract() {
        PeerOperations.registerContract(LocalContract.class, new LocalImpl(), LocalCodecs.ALL);

        assertTrue("契约的每个方法都要变成操作", PeerOperations.snapshot().containsKey("test.local.ping"));
        assertTrue(PeerOperations.snapshot().containsKey("test.local.echo"));
    }

    @Test
    public void shouldNotRegisterHalfAContractWhenOneNameCollides() {
        PeerOperations.register("test.local.ping", call -> PeerResult.of(call.payload()));

        try {
            PeerOperations.registerContract(LocalContract.class, new LocalImpl(), LocalCodecs.ALL);
            fail("有名字冲突时整份契约都不能登记：服务启动后撤不回来");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("test.local.ping"));
        }
        assertFalse("失败的登记不能留下半个契约", PeerOperations.snapshot().containsKey("test.local.echo"));
    }

    @Test
    public void shouldRegisterAWholeTableAtOnce() {
        PeerOperations.registerAll(Map.of(OP, call -> PeerResult.of(call.payload()),
                OTHER, call -> PeerResult.of(new byte[0])));

        assertTrue(PeerOperations.snapshot().containsKey(OP));
        assertTrue(PeerOperations.snapshot().containsKey(OTHER));
    }

    @Test
    public void shouldNotRegisterHalfATableWhenOneNameCollides() {
        PeerOperations.register(OP, call -> PeerResult.of(call.payload()));

        try {
            PeerOperations.registerAll(Map.of(OP, call -> PeerResult.of(new byte[0]),
                    OTHER, call -> PeerResult.of(new byte[0])));
            fail("有名字冲突时整组都不能登记：服务启动后撤不回来");
        } catch (IllegalStateException expected) {
            assertTrue("报错要回显冲突的名字，实际：" + expected.getMessage(),
                    expected.getMessage().contains(OP));
        }
        assertFalse("失败的登记不能留下半个表", PeerOperations.snapshot().containsKey(OTHER));
    }

    @Test
    public void shouldRejectATableThatUsesTheReservedName() {
        try {
            PeerOperations.registerAll(Map.of(OTHER, call -> PeerResult.of(new byte[0]),
                    PeerOperations.OPERATION_INFO, call -> PeerResult.of(new byte[0])));
            fail("整表登记也要拒绝保留名");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains(PeerOperations.OPERATION_INFO));
        }
        assertFalse("失败的登记不能留下半个表", PeerOperations.snapshot().containsKey(OTHER));
    }

    @Test
    public void shouldRejectAWholeTableWhileSealed() {
        PeerOperations.seal();

        try {
            PeerOperations.registerAll(Map.of(OTHER, call -> PeerResult.of(new byte[0])));
            fail("服务启动后整表登记必须抛");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("重启"));
        }
        assertFalse(PeerOperations.snapshot().containsKey(OTHER));
    }

    @Test
    public void shouldAllowRegisteringAgainAfterUnseal() {
        PeerOperations.register(OP, call -> PeerResult.of(call.payload()));
        PeerOperations.seal();
        PeerOperations.unseal();

        PeerOperations.register(OTHER, call -> PeerResult.of(new byte[0]));

        assertTrue("解封之后必须能登记（关闭后重启的场景）", PeerOperations.snapshot().containsKey(OTHER));
    }

    // ------------------------------------------------------------------ 契约样例

    /** 只用于「按契约登记」的用例：登记不涉及调用，所以编解码可以是空实现。 */
    @PeerContract("test.local")
    interface LocalContract {

        int ping();

        String echo(String text);
    }

    static final class LocalImpl implements LocalContract {

        @Override
        public int ping() {
            return 1;
        }

        @Override
        public String echo(String text) {
            return text;
        }
    }

    static final class LocalCodecs {

        static final Map<String, PeerMethodCodec> ALL = Map.of("ping", codec(), "echo", codec());

        private static PeerMethodCodec codec() {
            return new PeerMethodCodec() {

                @Override
                public byte[] encodeRequest(Object[] arguments) {
                    return new byte[0];
                }

                @Override
                public Object[] decodeRequest(byte[] payload) {
                    return new Object[0];
                }

                @Override
                public byte[] encodeReply(Object result) {
                    return new byte[0];
                }

                @Override
                public Object decodeReply(byte[] payload) {
                    return null;
                }
            };
        }
    }
}
