package com.zyd.game.gameserver.crossserver;

import com.zyd.game.base.util.LogLevel;
import com.zyd.game.base.util.LogSink;
import org.junit.After;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

/**
 * {@link CrossServerRuntime} 的登记契约：<b>同一用途只允许一个</b>、不同用途可共存、注销按身份比对。
 *
 * <p><b>为什么这几条值得测</b>：登记是进程级静态状态，错了不会报错 ——
 * 同一用途登记两个的表现是「连接数翻倍、日志两份、调用方只看得到其中一条的结论」；
 * 注销时无条件 {@code remove(purpose)} 的表现是「关掉旧网关之后，新网关从业务侧消失了」。
 * 两种都要到运行期才发现，这里各一条用例就能钉住。
 *
 * <p><b>用例用的是真网关</b>（不是替身）：{@code CrossServerGateway} 是 {@code final}、构造私有，
 * 而「建网关」本来就不连（gRPC 通道惰性连接），所以指向一个不会有人监听的端口既安全又真实。
 */
public class CrossServerRuntimeTest {

    private final RecordingSink logs = new RecordingSink();

    private final List<CrossServerGateway> created = new ArrayList<>();

    @After
    public void clearRegistry() {
        for (CrossServerGateway gateway : created) {
            CrossServerRuntime.uninstall(gateway);
            gateway.close();
        }
        created.clear();
    }

    @Test
    public void shouldInstallAndExposeByPurpose() {
        CrossServerGateway gateway = gateway("ranking");

        CrossServerRuntime.install(gateway);

        assertSame(gateway, CrossServerRuntime.current("ranking").orElseThrow());
        assertTrue("已登记的用途要能列出来（诊断用）", CrossServerRuntime.purposes().contains("ranking"));
    }

    @Test
    public void shouldRejectASecondGatewayForTheSamePurpose() {
        CrossServerRuntime.install(gateway("ranking"));

        try {
            CrossServerRuntime.install(gateway("ranking"));
            fail("同一用途登记第二个必须抛：两条通道连同一对端，调用方只看得到其中一条的结论");
        } catch (IllegalStateException expected) {
            assertTrue("报错要回显冲突的用途，实际：" + expected.getMessage(),
                    expected.getMessage().contains("ranking"));
        }
    }

    @Test
    public void shouldAllowDifferentPurposes() {
        CrossServerGateway ranking = gateway("ranking");
        CrossServerGateway cross = gateway("cross");

        CrossServerRuntime.install(ranking);
        CrossServerRuntime.install(cross);

        assertSame(ranking, CrossServerRuntime.current("ranking").orElseThrow());
        assertSame(cross, CrossServerRuntime.current("cross").orElseThrow());
        assertEquals("两个用途都要在列表里", 2, CrossServerRuntime.purposes().size());
    }

    @Test
    public void shouldOnlyUninstallTheRegisteredOne() {
        CrossServerGateway registered = gateway("ranking");
        CrossServerRuntime.install(registered);

        assertFalse("注销一个没登记过的网关不能把当前的清掉",
                CrossServerRuntime.uninstall(gateway("ranking")));
        assertTrue("当前的必须还在", CrossServerRuntime.current("ranking").isPresent());

        assertTrue("注销登记的那个要成功", CrossServerRuntime.uninstall(registered));
        assertTrue("注销之后必须为空", CrossServerRuntime.current("ranking").isEmpty());
        assertFalse("重复注销返回 false（不是异常：关服路径可能重复调用）",
                CrossServerRuntime.uninstall(registered));
    }

    @Test
    public void shouldTreatUnknownOrBlankPurposeAsEmpty() {
        assertTrue("没登记的用途返回空，不是异常", CrossServerRuntime.current("nope").isEmpty());
        assertTrue("空用途返回空（调用方多半是没配）", CrossServerRuntime.current("  ").isEmpty());
        assertTrue(CrossServerRuntime.current(null).isEmpty());
    }

    // ------------------------------------------------------------------ 测试样例

    /** 指向一个不会有人监听的端口的真网关（建网关不连，见类注释）。 */
    private CrossServerGateway gateway(String purpose) {
        CrossServerGateway gateway = CrossServerGateway.start(
                new CrossServerGatewayConfig(purpose, "127.0.0.1", 1, 1_000L), logs);
        created.add(gateway);
        return gateway;
    }

    /** 只记事件名（形状由 {@code Logs} 与发布侧的用例钉住）。 */
    private static final class RecordingSink implements LogSink {

        private final List<String> events = Collections.synchronizedList(new ArrayList<>());

        @Override
        public void log(LogLevel level, String event, Map<String, Object> fields) {
            events.add(event);
        }
    }
}
