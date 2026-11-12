package com.zyd.game.rpc.crossserver;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.After;
import org.junit.Test;

import com.zyd.game.rpc.peer.contract.PeerMethodCodec;

/**
 * {@link CrossServerOperations} 的登记契约：同名拒绝、保留名拒绝、<b>启动后不许再登记</b>、
 * 按契约登记要「全上或全不上」。
 *
 * <p><b>为什么这几条值得测</b>：三种错都不报错 —— 同名操作谁生效取决于登记顺序（症状是
 * 「A 的调用进了 B 的处理器」）；启动后登记的操作永远不会被分发（对端只看到 {@code UNSUPPORTED}，
 * 与「根本没写」一样）；半个契约会让进程「看起来注册成功、实际少一半操作」。
 */
public class CrossServerOperationsTest {

    private static final String OP = "test.cross.op";

    private static final String OTHER = "test.cross.other";

    @After
    public void clearRegistry() {
        CrossServerOperations.unseal();
        CrossServerOperations.unregister(OP);
        CrossServerOperations.unregister(OTHER);
        for (String name : CrossCalcCodec.ALL.keySet()) {
            CrossServerOperations.unregister("test.cross." + name);
        }
    }

    @Test
    public void shouldRegisterAndExposeInSnapshot() {
        CrossServerOperations.register(OP, call -> call.payload());

        assertNotNull("登记之后必须出现在快照里（进程就是按快照起服务的）",
                CrossServerOperations.snapshot().get(OP));
    }

    @Test
    public void shouldRejectADuplicateName() {
        CrossServerOperations.register(OP, call -> call.payload());

        try {
            CrossServerOperations.register(OP, call -> new byte[0]);
            fail("同名操作必须拒绝：两个实现只有一个生效，而生效的是哪个取决于登记顺序");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains(OP));
        }
    }

    @Test
    public void shouldRejectTheReservedDiagnosticName() {
        try {
            CrossServerOperations.register(CrossServerProcess.OPERATION_INFO, call -> new byte[0]);
            fail("保留名必须拒绝：覆盖它会让「这次路由的结论」这个诊断命令开始撒谎");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains(CrossServerProcess.OPERATION_INFO));
        }
    }

    @Test
    public void shouldRejectABlankName() {
        try {
            CrossServerOperations.register(" ", call -> new byte[0]);
            fail("空名字必须拒绝：对端就是按名字找处理器的");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("不能为空"));
        }
    }

    @Test
    public void shouldRejectRegistrationAndUnregistrationWhileSealed() {
        CrossServerOperations.register(OP, call -> call.payload());
        CrossServerOperations.seal();

        try {
            CrossServerOperations.register(OTHER, call -> new byte[0]);
            fail("进程启动后再登记必须抛：登记成功但永远不会被分发，是最难查的形态");
        } catch (IllegalStateException expected) {
            assertTrue("报错要说清「操作表已固定」并给出出路，实际：" + expected.getMessage(),
                    expected.getMessage().contains("重启"));
        }
        assertFalse("运行期间不允许注销（同样会「成功但没效果」）", CrossServerOperations.unregister(OP));
        assertTrue(CrossServerOperations.snapshot().containsKey(OP));
    }

    @Test
    public void shouldAllowRegisteringAgainAfterUnseal() {
        CrossServerOperations.seal();
        CrossServerOperations.unseal();

        CrossServerOperations.register(OTHER, call -> new byte[0]);

        assertTrue("解封之后必须能登记（关闭后重启的场景）", CrossServerOperations.snapshot().containsKey(OTHER));
    }

    @Test
    public void shouldRegisterAWholeContract() {
        CrossServerOperations.registerContract(CrossCalcContract.class, new CrossCalcCodec.Impl(),
                CrossCalcCodec.ALL);

        assertTrue(CrossServerOperations.snapshot().containsKey("test.cross.add"));
        assertTrue(CrossServerOperations.snapshot().containsKey("test.cross.boom"));
    }

    @Test
    public void shouldNotRegisterHalfAContractWhenOneNameCollides() {
        CrossServerOperations.register("test.cross.add", call -> call.payload());

        try {
            CrossServerOperations.registerContract(CrossCalcContract.class, new CrossCalcCodec.Impl(),
                    CrossCalcCodec.ALL);
            fail("有名字冲突时整份契约都不能登记：进程启动后撤不回来");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("test.cross.add"));
        }
        assertFalse("失败的登记不能留下半个契约",
                CrossServerOperations.snapshot().containsKey("test.cross.boom"));
    }

    @Test
    public void shouldRejectMismatchedCodecsWhenRegisteringAContract() {
        Map<String, PeerMethodCodec> extra = new LinkedHashMap<>(CrossCalcCodec.ALL);
        extra.put("addd", CrossCalcCodec.ALL.get("add"));

        try {
            CrossServerOperations.registerContract(CrossCalcContract.class, new CrossCalcCodec.Impl(), extra);
            fail("多出来的 codec 通常是方法名拼错，必须抛");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("不存在"));
        }
    }
}
