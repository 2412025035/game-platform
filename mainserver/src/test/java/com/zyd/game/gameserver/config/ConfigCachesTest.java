package com.zyd.game.gameserver.config;

import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;

/**
 * {@link ConfigCaches} 的"未初始化"语义（不需要库、不启动引擎）。
 *
 * <h2>为什么只测这两条</h2>
 * 它的初始化要真连资源库（{@code MyResourceRoot} 的静态初始化会读 workspace 配置），
 * 放进用例等于要求"必须有库"，那与 {@code mainserver} 现有的 2 条跳过用例不是一回事。
 * 能在这里钉住的是<b>失败时的可诊断性</b>：没初始化就取配置时，
 * 报错必须说清"先跑 ConfigCacheInitial"，而不是一个 {@code NullPointerException} ——
 * 后者会把人引向"某个字段没赋值"，而真正的原因是"在静态初始化里读了配置"。
 *
 * <h2>前提</h2>
 * 本用例假设同一 JVM 里没有别人成功调用过 {@link ConfigCaches#initial}。
 * {@code mainserver} 的用例都不启动基础设施（见 {@code InfrastructureBootstrap} 的替身说明），
 * 所以这条前提在当前用例集里成立。
 */
public class ConfigCachesTest {

    @Test
    public void readingBeforeInitializationShouldNameTheMissingStep() {
        try {
            ConfigCaches.common();
            fail("未初始化就取公共配置必须抛异常，不能返回 null");
        } catch (IllegalStateException expected) {
            assertTrue("异常消息要指名先跑哪一步：" + expected.getMessage(),
                    expected.getMessage().contains("ConfigCacheInitial"));
        }
        try {
            ConfigCaches.packageState();
            fail("未初始化就取包状态配置必须抛异常");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("ConfigCacheInitial"));
        }
    }

    @Test
    public void destroyBeforeInitializationIsANoOp() {
        // 逆序回收时如果前一步失败，这里会被调用；抛异常会把真正的原因盖掉。
        ConfigCaches.destroy();
        ConfigCaches.destroy();
    }
}
