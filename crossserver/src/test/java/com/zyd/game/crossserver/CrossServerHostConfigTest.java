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
    public void matchQueueRedisIsRequiredWhenMatchPurposeEnabled() {
        Properties properties = valid();
        properties.setProperty("purposes", "ddz-match,ddz-room");
        try {
            CrossServerHostConfig.parse(properties, Path.of("test.properties"));
            fail("启用 ddz-match 却缺匹配队列 Redis 必须在启动期报错，不能等运行期所有入队被拒");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("matchQueue.redis.host"));
            assertTrue(expected.getMessage().contains("matchQueue.redis.port"));
        }
    }

    @Test
    public void matchQueueRedisIsParsedWhenConfigured() {
        Properties properties = valid();
        properties.setProperty("purposes", "ddz-match,ddz-room");
        properties.setProperty("matchQueue.redis.host", "10.0.0.21");
        properties.setProperty("matchQueue.redis.port", "6380");
        properties.setProperty("matchQueue.redis.db", "2");
        CrossServerHostConfig config = CrossServerHostConfig.parse(properties, Path.of("test.properties"));
        assertEquals(java.util.Set.of("ddz-match", "ddz-room"), config.purposes());
        assertEquals("10.0.0.21", config.matchQueueRedis().host());
        assertEquals(6380, config.matchQueueRedis().port());
        assertEquals(2, config.matchQueueRedis().db());
    }

    @Test
    public void matchQueueRedisDefaultsDbToZeroAndRejectsBadPort() {
        Properties properties = valid();
        properties.setProperty("matchQueue.redis.host", "10.0.0.21");
        properties.setProperty("matchQueue.redis.port", "6379");
        assertEquals(0, CrossServerHostConfig.parse(properties, Path.of("test.properties")).matchQueueRedis().db());

        properties.setProperty("matchQueue.redis.port", "70000");
        try {
            CrossServerHostConfig.parse(properties, Path.of("test.properties"));
            fail("端口越界必须报错");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("matchQueue.redis.port"));
        }
    }

    @Test
    public void matchQueueRedisHostWithoutPortIsRejected() {
        Properties properties = valid();
        properties.setProperty("matchQueue.redis.host", "10.0.0.21");
        try {
            CrossServerHostConfig.parse(properties, Path.of("test.properties"));
            fail("只配 host 不配 port 必须报错");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("matchQueue.redis.port"));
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

    @Test
    public void ticketRedisFallsBackToMatchQueueRedisWhenUnset() {
        Properties properties = valid();
        properties.setProperty("matchQueue.redis.host", "10.0.0.21");
        properties.setProperty("matchQueue.redis.port", "6380");
        properties.setProperty("matchQueue.redis.db", "2");
        CrossServerHostConfig config = CrossServerHostConfig.parse(properties, Path.of("test.properties"));
        assertEquals("10.0.0.21", config.ticketRedis().host());
        assertEquals(6380, config.ticketRedis().port());
        assertEquals(2, config.ticketRedis().db());
    }

    @Test
    public void ticketRedisCanBeConfiguredSeparatelyAndPartialConfigIsRejected() {
        Properties properties = valid();
        properties.setProperty("matchQueue.redis.host", "10.0.0.21");
        properties.setProperty("matchQueue.redis.port", "6379");
        properties.setProperty("ticket.redis.host", "10.0.0.22");
        properties.setProperty("ticket.redis.port", "6381");
        properties.setProperty("ticket.redis.db", "3");
        CrossServerHostConfig config = CrossServerHostConfig.parse(properties, Path.of("test.properties"));
        assertEquals("10.0.0.22", config.ticketRedis().host());
        assertEquals(6381, config.ticketRedis().port());
        assertEquals("独立配置优先于匹配队列回落", 3, config.ticketRedis().db());

        properties.remove("ticket.redis.port");
        try {
            CrossServerHostConfig.parse(properties, Path.of("test.properties"));
            fail("显式配了 ticket.redis.host 却不配 port 必须报错，不能静默回落");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("ticket.redis.port"));
        }
    }

    @Test
    public void metricsPortDefaultsOffAndRejectsOutOfRange() {
        CrossServerHostConfig defaults = CrossServerHostConfig.parse(valid(), Path.of("test.properties"));
        assertEquals("未配置时不监听指标端口", 0, defaults.metricsPort());
        assertEquals("127.0.0.1", defaults.metricsBindAddress());

        Properties configured = valid();
        configured.setProperty("metrics.port", "9105");
        configured.setProperty("metrics.bindAddress", "0.0.0.0");
        CrossServerHostConfig config = CrossServerHostConfig.parse(configured, Path.of("test.properties"));
        assertEquals(9105, config.metricsPort());
        assertEquals("0.0.0.0", config.metricsBindAddress());

        Properties bad = valid();
        bad.setProperty("metrics.port", "70000");
        try {
            CrossServerHostConfig.parse(bad, Path.of("test.properties"));
            fail("metrics.port 越界必须报错");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("metrics.port"));
        }
    }
}
