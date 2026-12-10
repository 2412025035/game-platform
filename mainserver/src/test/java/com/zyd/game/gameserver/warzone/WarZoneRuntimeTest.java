package com.zyd.game.gameserver.warzone;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.Optional;

import org.junit.After;
import org.junit.Test;

import com.zyd.game.misc.warzone.WarZoneSnapshot;
import com.zyd.game.misc.warzone.sync.Readiness;

/**
 * {@link WarZoneRuntime} 的登记契约：<b>一个进程只允许一个</b>，且注销要按身份比对。
 *
 * <p><b>为什么这两条值得测</b>：登记是进程级静态状态，错了不会报错 ——
 * 两个模块同时登记的表现是「两边各自刷新、日志里两条不同的 loadedVersion」；
 * 注销时无条件清空的表现是「关掉旧模块之后，新模块从管理命令里消失了」。
 * 两种都要到运行期才发现，而这里各一条用例就能钉住。
 */
public class WarZoneRuntimeTest {

    @After
    public void clearRegistry() {
        WarZoneRuntime.current().ifPresent(WarZoneRuntime::uninstall);
    }

    @Test
    public void shouldInstallAndExposeTheStatus() {
        FakeStatus status = new FakeStatus("ranking");

        WarZoneRuntime.install(status);

        assertSame(status, WarZoneRuntime.current().orElseThrow());
    }

    @Test
    public void shouldRejectSecondInstall() {
        WarZoneRuntime.install(new FakeStatus("ranking"));

        try {
            WarZoneRuntime.install(new FakeStatus("cross"));
            fail("第二次登记必须抛：两个模块会各自刷新，而没有任何一条报错");
        } catch (IllegalStateException expected) {
            assertTrue("报错要回显已经登记的那个用途，实际：" + expected.getMessage(),
                    expected.getMessage().contains("ranking"));
        }
    }

    @Test
    public void shouldOnlyUninstallTheRegisteredOne() {
        FakeStatus registered = new FakeStatus("ranking");
        WarZoneRuntime.install(registered);

        assertFalse("注销一个没登记过的对象不能把当前的清掉",
                WarZoneRuntime.uninstall(new FakeStatus("other")));
        assertTrue("当前的必须还在", WarZoneRuntime.current().isPresent());

        assertTrue("注销登记的那个要成功", WarZoneRuntime.uninstall(registered));
        assertTrue("注销之后必须为空", WarZoneRuntime.current().isEmpty());
        assertFalse("重复注销返回 false（不是异常：关服路径可能重复调用）",
                WarZoneRuntime.uninstall(registered));
    }

    /** 只用于登记的最小读面：所有读取方法都不会被这些用例调用。 */
    private static final class FakeStatus implements WarZoneStatus {

        private final String purpose;

        private FakeStatus(String purpose) {
            this.purpose = purpose;
        }

        @Override
        public String purpose() {
            return purpose;
        }

        @Override
        public long revision() {
            return 0L;
        }

        @Override
        public Optional<WarZoneSnapshot> latest() {
            return Optional.empty();
        }

        @Override
        public Optional<WarZoneSnapshot> effectiveAt(long atMs) {
            return Optional.empty();
        }

        @Override
        public Readiness readiness(long atMs) {
            return new Readiness(purpose, atMs, Readiness.Status.NOT_READY_NO_DATA, 0L, 0L, "未加载");
        }

        @Override
        public long loadedVersion() {
            return 0L;
        }

        @Override
        public long refreshCount() {
            return 0L;
        }

        @Override
        public long failedRefreshCount() {
            return 0L;
        }
    }
}
