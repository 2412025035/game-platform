package com.zyd.game.gameserver.writebehind;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.After;
import org.junit.Test;

import com.zyd.game.misc.writebehind.FlushParamSource;
import com.zyd.game.misc.writebehind.FlushRegistry;

/**
 * <b>「一份写缓存只有一个驱动者」的静态保证</b>：{@link FlushRuntime} 只能装一次。
 *
 * <h2>为什么这条要有用例</h2>
 * 「同一份写缓存被两条周期任务驱动」不会报错、不会写坏数据，只会让刷库间隔这个参数失去意义、
 * 让失败计数翻倍、让监控出现两条曲线 —— 而这三种现象都会被归因到别处（「库慢」「配置没生效」）。
 * 静态保证在这里：装配点只有一个，重复装配当场失败。
 */
public class FlushRuntimeTest {

    @After
    public void clear() {
        FlushRuntime.uninstall();
    }

    private static FlushRegistry registry() {
        return new FlushRegistry(FlushParamSource.NONE);
    }

    @Test
    public void secondInstallIsRejected() {
        FlushRuntime.install(registry());

        try {
            FlushRuntime.install(registry());
            fail("重复安装必须当场失败：它会变成「同一份写缓存被两条周期任务驱动」");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("已经安装过"));
        }
    }

    @Test
    public void statusIsDisabledBeforeInstall() {
        assertEquals("disabled", FlushRuntime.status());
        assertTrue(FlushRuntime.registry().isEmpty());
    }

    @Test
    public void uninstallIsIdempotentAndAllowsReinstall() {
        FlushRuntime.install(registry());
        FlushRuntime.uninstall();
        FlushRuntime.uninstall();

        assertEquals("disabled", FlushRuntime.status());
        FlushRuntime.install(registry());
        assertTrue("卸载后可以再装（关服→重启的用例路径）", FlushRuntime.registry().isPresent());
    }
}
