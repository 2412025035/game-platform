package com.zyd.game.gameserver.monitor;

import org.junit.After;
import org.junit.Test;

import java.util.Optional;

import static org.junit.Assert.*;

/**
 * {@link MetricsConfig} 的配置优先级与失败语义。
 *
 * <p>XML 回退依赖 {@code AppConfig} 的不可变快照，不适合在纯单例测试里随意改写；
 * 因此这里把 {@code -D} 路径测全（它优先于 XML），XML 键名另由常量断言守住。
 * 每个用例结束清理系统属性，避免污染同 JVM 的其它测试。
 */
public class MetricsConfigTest {

    @After
    public void clearProperties() {
        System.clearProperty(MetricsConfig.PORT_PROPERTY);
        System.clearProperty(MetricsConfig.BIND_ADDRESS_PROPERTY);
        System.clearProperty(MetricsConfig.RELEASE_GROUP_PROPERTY);
    }

    @Test
    public void systemPropertyWinsAndDefaultBindAddressIsLoopback() {
        System.setProperty(MetricsConfig.PORT_PROPERTY, "9100");
        MetricsConfig config = MetricsConfig.fromSettings().orElseThrow(AssertionError::new);
        assertEquals(9100, config.port());
        assertEquals(MetricsConfig.DEFAULT_BIND_ADDRESS, config.bindAddress());
    }

    @Test
    public void explicitBindAddressIsTrimmed() {
        System.setProperty(MetricsConfig.PORT_PROPERTY, "0");
        System.setProperty(MetricsConfig.BIND_ADDRESS_PROPERTY, " 127.0.0.2 ");
        MetricsConfig config = MetricsConfig.fromSettings().orElseThrow(AssertionError::new);
        assertEquals(0, config.port());
        assertEquals("127.0.0.2", config.bindAddress());
    }

    @Test
    public void invalidPortNamesTheProperty() {
        System.setProperty(MetricsConfig.PORT_PROPERTY, "not-a-port");
        try {
            MetricsConfig.fromSettings();
            fail("配了非法端口必须启动期失败，不能静默当成未启用");
        } catch (IllegalArgumentException e) {
            assertTrue("错误信息应指名配置来源：" + e.getMessage(),
                    e.getMessage().contains(MetricsConfig.PORT_PROPERTY));
        }
    }

    @Test
    public void outOfRangePortIsRejected() {
        try {
            new MetricsConfig(70_000, "127.0.0.1");
            fail("端口必须在 0–65535");
        } catch (IllegalArgumentException expected) {
            // expected
        }
        try {
            new MetricsConfig(-1, "127.0.0.1");
            fail("负数端口必须拒绝");
        } catch (IllegalArgumentException expected) {
            // expected
        }
    }

    @Test
    public void blankBindAddressIsRejected() {
        try {
            new MetricsConfig(9100, "  ");
            fail("空白绑定地址必须拒绝");
        } catch (IllegalArgumentException expected) {
            // expected
        }
    }

    @Test
    public void xmlKeyNamesArePartOfDeploymentContract() {
        assertEquals("MetricsPort", MetricsConfig.XML_KEY_PORT);
        assertEquals("MetricsBindAddress", MetricsConfig.XML_KEY_BIND_ADDRESS);
        assertEquals("MetricsReleaseGroup", MetricsConfig.XML_KEY_RELEASE_GROUP);
        assertEquals("com.zyd.game.metrics.port", MetricsConfig.PORT_PROPERTY);
        assertEquals("com.zyd.game.metrics.bindAddress", MetricsConfig.BIND_ADDRESS_PROPERTY);
        assertEquals("com.zyd.game.metrics.releaseGroup", MetricsConfig.RELEASE_GROUP_PROPERTY);
    }

    @Test
    public void releaseGroupDefaultsToEmptyWhenNotConfigured() {
        System.setProperty(MetricsConfig.PORT_PROPERTY, "9100");
        MetricsConfig config = MetricsConfig.fromSettings().orElseThrow(AssertionError::new);
        assertEquals("", config.releaseGroup());
    }

    @Test
    public void releaseGroupSystemPropertyIsTrimmedAndValidated() {
        System.setProperty(MetricsConfig.PORT_PROPERTY, "9100");
        System.setProperty(MetricsConfig.RELEASE_GROUP_PROPERTY, "  canary-a  ");
        MetricsConfig config = MetricsConfig.fromSettings().orElseThrow(AssertionError::new);
        assertEquals("canary-a", config.releaseGroup());
    }

    @Test
    public void invalidReleaseGroupIsRejectedAtStartup() {
        for (String bad : new String[]{"canary a", "组", "a/b", "x".repeat(33)}) {
            try {
                new MetricsConfig(9100, "127.0.0.1", bad);
                fail("非法 release_group 必须启动期失败：" + bad);
            } catch (IllegalArgumentException e) {
                assertTrue("错误信息应指名配置来源：" + e.getMessage(),
                        e.getMessage().contains(MetricsConfig.RELEASE_GROUP_PROPERTY));
            }
        }
        // 空白串等价未配置（不输出标签），而不是报错
        assertEquals("", new MetricsConfig(9100, "127.0.0.1", "   ").releaseGroup());
        assertEquals("", new MetricsConfig(9100, "127.0.0.1", null).releaseGroup());
    }

    /** 未配置时应为空；若测试环境的 XML 恰好配了端口，本断言不适用，故只在 -D 清空且 XML 未配时校验。 */
    @Test
    public void emptySystemPropertyDoesNotThrow() {
        System.setProperty(MetricsConfig.PORT_PROPERTY, "   ");
        Optional<MetricsConfig> config = MetricsConfig.fromSettings();
        // 空白 -D 视为未设置；是否为空取决于测试资源 XML，这里只断言不抛且端口合法。
        config.ifPresent(value -> assertTrue(value.port() >= 0));
    }
}
