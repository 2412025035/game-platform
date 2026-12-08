package com.zyd.game.crossserver;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.nio.file.Path;
import java.util.Properties;

import org.junit.Test;

import com.zyd.game.misc.warzone.placement.CrossNodeRole;

/**
 * 跨服配置解析：必填键、越界值、互相矛盾、未知键。
 */
public class CrossServerHostConfigTest {

    private static Properties valid() {
        Properties properties = new Properties();
        properties.setProperty("nodeId", "cross-1");
        properties.setProperty("purposes", "activity_a,activity_b");
        properties.setProperty("listenPort", "0");
        properties.setProperty("advertiseHost", "10.0.0.11");
        properties.setProperty("control.host", "10.0.0.5");
        properties.setProperty("control.port", "9527");
        properties.setProperty("nodePools", "default");
        return properties;
    }

    @Test
    public void minimalConfigShouldParseWithDefaults() {
        CrossServerHostConfig config = CrossServerHostConfig.parse(valid(), Path.of("test.properties"));

        assertEquals("cross-1", config.nodeId());
        assertEquals(CrossNodeRole.PRIMARY, config.role());
        assertEquals(java.util.Set.of("activity_a", "activity_b"), config.purposes());
        assertEquals(15_000L, config.leaseTtlMs());
        assertEquals(5_000L, config.renewIntervalMs());
        assertEquals(2_000L, config.fenceLeadMs());
        assertEquals("10.0.0.11", config.nodeInfo(3L, 9101).host());
        assertEquals(9101, config.nodeInfo(3L, 9101).port());
        assertEquals(3L, config.nodeInfo(3L, 9101).generation());
    }

    @Test
    public void unknownKeyShouldFailLoudly() {
        Properties properties = valid();
        properties.setProperty("leaseTTLMs", "5000");
        try {
            CrossServerHostConfig.parse(properties, Path.of("test.properties"));
            fail("拼错的键必须报错：静默落到默认值会让「改了没生效」");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("leaseTTLMs"));
            assertTrue(expected.getMessage().contains("leaseTtlMs"));
        }
    }

    @Test
    public void missingRequiredKeysShouldBeReportedTogether() {
        Properties properties = new Properties();
        properties.setProperty("nodeId", "cross-1");
        try {
            CrossServerHostConfig.parse(properties, Path.of("test.properties"));
            fail("缺键必须拒绝");
        } catch (IllegalArgumentException expected) {
            String message = expected.getMessage();
            assertTrue(message.contains("purposes"));
            assertTrue(message.contains("listenPort"));
            assertTrue(message.contains("advertiseHost"));
            assertTrue(message.contains("control.host"));
        }
    }

    @Test
    public void fenceLeadMustBeSmallerThanTtl() {
        Properties properties = valid();
        properties.setProperty("leaseTtlMs", "5000");
        properties.setProperty("fenceLeadMs", "5000");
        try {
            CrossServerHostConfig.parse(properties, Path.of("test.properties"));
            fail("提前量不小于 TTL 时「提前自裁」永远晚于控制面判定过期");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("fenceLeadMs"));
        }
    }

    @Test
    public void renewIntervalMustBeSmallerThanTtl() {
        Properties properties = valid();
        properties.setProperty("leaseTtlMs", "5000");
        properties.setProperty("renewIntervalMs", "5000");
        try {
            CrossServerHostConfig.parse(properties, Path.of("test.properties"));
            fail("续租间隔不小于 TTL 时一次正常抖动就会让租约过期");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("renewIntervalMs"));
        }
    }
}
