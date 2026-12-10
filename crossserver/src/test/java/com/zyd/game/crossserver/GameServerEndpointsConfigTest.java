package com.zyd.game.crossserver;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.nio.file.Path;
import java.util.Optional;
import java.util.Properties;

import org.junit.Test;

/**
 * 回源地址表（{@code gameServer.*}）的解析与查表。
 *
 * <p>这条配置的失效方式很隐蔽：写错了不会启动失败，只会让某个区服的结算永远回源失败
 * （收件箱里没东西、日志里只有 UNREACHABLE）。所以这里既钉「必须解析出来」，也钉「写错要报错」。
 */
public class GameServerEndpointsConfigTest {

    private static Properties valid() {
        Properties properties = new Properties();
        properties.setProperty("nodeId", "cross-1");
        properties.setProperty("purposes", "activity_a");
        properties.setProperty("listenPort", "0");
        properties.setProperty("advertiseHost", "10.0.0.11");
        properties.setProperty("control.host", "10.0.0.5");
        properties.setProperty("control.port", "9527");
        return properties;
    }

    @Test
    public void zoneEntriesAndDefaultShouldBothBeUsable() {
        Properties properties = valid();
        properties.setProperty("gameServer.zone.1", "10.0.1.1:9200");
        properties.setProperty("gameServer.zone.18", "game-18.internal:9201");
        properties.setProperty("gameServer.default", "10.0.9.9:9300");

        CrossServerHostConfig config = CrossServerHostConfig.parse(properties, Path.of("test.properties"));
        GameServerEndpoints endpoints = config.endpoints();

        assertEquals("10.0.1.1", endpoints.of(1).orElseThrow().host());
        assertEquals(9200, endpoints.of(1).orElseThrow().port());
        assertEquals("game-18.internal", endpoints.of(18).orElseThrow().host());
        assertEquals("未列出的区服必须落到 default", "10.0.9.9", endpoints.of(999).orElseThrow().host());
    }

    @Test
    public void withoutDefaultUnknownZoneHasNoEndpoint() {
        Properties properties = valid();
        properties.setProperty("gameServer.zone.1", "10.0.1.1:9200");

        CrossServerHostConfig config = CrossServerHostConfig.parse(properties, Path.of("test.properties"));

        assertEquals(Optional.empty(), config.endpoints().of(999));
        assertNull("没有配 default 就是 null，不要编一个地址", config.defaultGameServer());
    }

    @Test
    public void badZoneIdShouldFailLoudly() {
        assertProblem("gameServer.zone.abc", "10.0.1.1:9200", "zoneId");
        assertProblem("gameServer.zone.0", "10.0.1.1:9200", "zoneId");
    }

    @Test
    public void badEndpointShouldFailLoudly() {
        assertProblem("gameServer.zone.1", "10.0.1.1", "host:port");
        assertProblem("gameServer.zone.1", "10.0.1.1:70000", "越界");
        assertProblem("gameServer.zone.1", "10.0.1.1:notaport", "整数");
        assertProblem("gameServer.default", ":", "host:port");
    }

    @Test
    public void endpointParseShouldTrimAndValidate() {
        GameServerEndpoint endpoint = GameServerEndpoint.parse("  10.0.1.1:9200 ");

        assertEquals("10.0.1.1", endpoint.host());
        assertEquals(9200, endpoint.port());
        assertEquals("10.0.1.1:9200", endpoint.address());
    }

    private static void assertProblem(String key, String value, String expectedFragment) {
        Properties properties = valid();
        properties.setProperty(key, value);
        try {
            CrossServerHostConfig.parse(properties, Path.of("test.properties"));
            fail("「" + key + "」=「" + value + "」必须报错（静默忽略会让某区服永远回源失败）");
        } catch (IllegalArgumentException expected) {
            assertTrue("报错要指名这个键与原因，实际：" + expected.getMessage(),
                    expected.getMessage().contains(key) && expected.getMessage().contains(expectedFragment));
        }
    }
}
