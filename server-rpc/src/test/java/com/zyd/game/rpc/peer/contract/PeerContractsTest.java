package com.zyd.game.rpc.peer.contract;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.List;

import org.junit.Test;

/**
 * {@link PeerContracts} 的校验：<b>契约写错时要在绑定/创建时就炸</b>，而不是等到联调。
 *
 * <p><b>为什么这五条值得测</b>：它们都「编译通过、运行期才暴露」，而且暴露的形态极具误导性 ——
 * 重载 → 其中一个方法永远调不到；静态方法 / default 方法 → 看起来是契约的一部分，实际永远走不到网络；
 * 没标注解 / 前缀为空 → 操作名无从谈起。每条都只用一行反射就能钉住。
 */
public class PeerContractsTest {

    @Test
    public void shouldNameOperationsWithTheAnnotationPrefix() {
        assertEquals("test.calc", PeerContracts.prefixOf(CalculatorContract.class));
        assertEquals("test.calc.add", PeerContracts.operationOf(CalculatorContract.class, "add"));
        assertEquals(List.of("add", "boom", "echo", "rejected", "reset"),
                List.copyOf(PeerContracts.methodsOf(CalculatorContract.class).keySet()));
    }

    @Test
    public void shouldRejectANonInterface() {
        try {
            PeerContracts.prefixOf(String.class);
            fail("类不是契约：接口才是协议");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("必须是接口"));
        }
    }

    @Test
    public void shouldRejectAContractWithoutTheAnnotation() {
        try {
            PeerContracts.prefixOf(Unannotated.class);
            fail("没标 @PeerContract 就没有操作名前缀");
        } catch (IllegalArgumentException expected) {
            assertTrue("报错要点出缺注解，实际：" + expected.getMessage(),
                    expected.getMessage().contains("@PeerContract"));
        }
    }

    @Test
    public void shouldRejectABlankPrefix() {
        try {
            PeerContracts.prefixOf(BlankPrefix.class);
            fail("前缀为空就没法命名操作");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("前缀为空"));
        }
    }

    @Test
    public void shouldRejectOverloads() {
        try {
            PeerContracts.methodsOf(Overloaded.class);
            fail("重载会撞成一个操作名，其中一个永远调不到");
        } catch (IllegalArgumentException expected) {
            assertTrue("报错要说清是重载，实际：" + expected.getMessage(),
                    expected.getMessage().contains("重载"));
        }
    }

    @Test
    public void shouldRejectStaticAndDefaultMethods() {
        try {
            PeerContracts.methodsOf(WithStatic.class);
            fail("静态方法没有「被调用的对象」");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("静态方法"));
        }

        try {
            PeerContracts.methodsOf(WithDefault.class);
            fail("default 方法有本地实现，永远走不到网络");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("default"));
        }
    }

    @Test
    public void shouldRejectAnEmptyContract() {
        try {
            PeerContracts.methodsOf(Empty.class);
            fail("没有方法的契约没有意义");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("一个方法都没有"));
        }
    }

    @Test
    public void shouldRejectAnUnknownMethodName() {
        try {
            PeerContracts.operationOf(CalculatorContract.class, "addd");
            fail("方法名拼错必须立刻抛，而不是发一个对端不认识的请求");
        } catch (IllegalArgumentException expected) {
            assertTrue("报错要列出已知方法，实际：" + expected.getMessage(),
                    expected.getMessage().contains("add"));
        }
    }

    // ------------------------------------------------------------------ 测试样例

    interface Unannotated {
        int call();
    }

    @PeerContract(" ")
    interface BlankPrefix {
        int call();
    }

    @PeerContract("test.overload")
    interface Overloaded {
        int call();

        int call(int argument);
    }

    @PeerContract("test.static")
    interface WithStatic {
        int call();

        static int helper() {
            return 0;
        }
    }

    @PeerContract("test.default")
    interface WithDefault {
        int call();

        default int fallback() {
            return 0;
        }
    }

    @PeerContract("test.empty")
    interface Empty {
    }
}
