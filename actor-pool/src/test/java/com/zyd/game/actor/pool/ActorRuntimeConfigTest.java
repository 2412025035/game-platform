package com.zyd.game.actor.pool;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * {@link ActorRuntimeConfig} 的解析与校验用例。
 * <p>
 * 守的是「配置错误必须启动期失败」这条约定：这些类刻意不静默兜底，
 * 因为带着「以为配了其实没生效」的配置跑起来，排查成本远高于启动报错。
 * 所以每条校验都配一条用例，把「它真的会失败」钉住。
 * <p>
 * 只测包内可见的 {@code parse}、不碰单例：单例只能加载 classpath 上那一份文件。
 */
public class ActorRuntimeConfigTest {

    /** 三个 lane 齐全的最小文档。 */
    private static String document(String extraChildren) {
        return body(""
                + "<Lane name=\"CRITICAL\" window=\"64\"/>"
                + "<Lane name=\"NORMAL\" windowFactor=\"32\"/>"
                + "<Lane name=\"BEST_EFFORT\" window=\"32\"/>"
                + extraChildren);
    }

    private static String body(String children) {
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?><ActorRuntimeConfig>"
                + children
                + "</ActorRuntimeConfig>";
    }

    private static InputStream stream(String xml) {
        return new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8));
    }

    private static String expectParseFailure(String xml) {
        try {
            ActorRuntimeConfig.parse(stream(xml));
            fail("这份配置应当解析失败，但解析成功了：" + xml);
            return null;
        } catch (Exception expected) {
            return String.valueOf(expected.getMessage());
        }
    }

    @Test
    public void parsesLanesAndTypeCaps() throws Exception {
        ActorRuntimeConfig config = ActorRuntimeConfig.parse(stream(document(
                "<Type name=\"hot_type\" cap=\"7\"/>")));

        assertEquals(64, config.laneConfig(ActorLane.CRITICAL).explicitWindow());
        assertEquals(32, config.laneConfig(ActorLane.NORMAL).windowFactor());
        assertEquals(7, config.typeCap("hot_type").getAsInt());
        assertTrue("没有声明的类型 cap 必须为空（共享 lane 窗口，不是 0）",
                config.typeCap("no_such_type").isEmpty());
        assertEquals("config(<Type>)", config.typePermitSource("hot_type"));
        assertEquals("lane", config.typePermitSource("no_such_type"));
    }

    @Test
    public void typeCapResolutionUsesConfigOnlyWhenCodeDoesNotDeclareIt() throws Exception {
        ActorRuntimeConfig config = ActorRuntimeConfig.parse(stream(document(
                "<Type name=\"configured_only\" cap=\"7\"/>"
                        + "<Type name=\"code_and_config\" cap=\"8\"/>")));

        ActorTypeEntry.CapResolution configured =
                ActorTypeEntry.resolveCap("configured_only", 0, config);
        assertEquals(7, configured.cap());
        assertEquals("config(<Type>)", configured.source());

        ActorTypeEntry.CapResolution code =
                ActorTypeEntry.resolveCap("code_and_config", 3, config);
        assertEquals(3, code.cap());
        assertEquals("code(<constructor>)", code.source());

        ActorTypeEntry.CapResolution shared =
                ActorTypeEntry.resolveCap("no_cap", 0, config);
        assertEquals(0, shared.cap());
        assertEquals("lane", shared.source());
    }

    /**
     * lane 只能由代码声明：把它写成 {@code <Type>} 的属性必须启动期失败。
     * <p>
     * 为什么必须失败而不是忽略：{@code <Type lane="CRITICAL">} 看起来"配了就生效"，
     * 而实际上 lane 决定执行资源档位（窗口、默认 disposition），让它由配置覆盖等于
     * "同一条消息在不同机器上走不同调度语义" —— 排查时几乎无法从日志看出来。
     */
    @Test
    public void laneIsNotConfigurable() {
        String message = expectParseFailure(document("<Type name=\"hot_type\" cap=\"7\" lane=\"CRITICAL\"/>"));
        assertTrue("lane 写进 <Type> 必须按未知属性启动期失败：" + message,
                message.contains("Unknown attribute") && message.contains("lane"));
    }

    @Test
    public void unknownLaneNameFailsFastWithCandidates() {
        String message = expectParseFailure(body(
                "<Lane name=\"URGENT\" window=\"64\"/>"
                        + "<Lane name=\"NORMAL\" windowFactor=\"32\"/>"
                        + "<Lane name=\"BEST_EFFORT\" window=\"32\"/>"));
        assertTrue("报错必须列出合法 lane 名: " + message,
                message.contains("CRITICAL") && message.contains("NORMAL") && message.contains("BEST_EFFORT"));
    }

    @Test
    public void windowAndWindowFactorAreMutuallyExclusive() {
        String both = expectParseFailure(body(
                "<Lane name=\"CRITICAL\" window=\"64\" windowFactor=\"32\"/>"
                        + "<Lane name=\"NORMAL\" windowFactor=\"32\"/>"
                        + "<Lane name=\"BEST_EFFORT\" window=\"32\"/>"));
        assertTrue("必须说明二选一: " + both, both.contains("二选一"));

        String neither = expectParseFailure(body(
                "<Lane name=\"CRITICAL\"/>"
                        + "<Lane name=\"NORMAL\" windowFactor=\"32\"/>"
                        + "<Lane name=\"BEST_EFFORT\" window=\"32\"/>"));
        assertTrue("必须说明二选一: " + neither, neither.contains("二选一"));
    }

    @Test
    public void nonPositiveWindowFailsFast() {
        String message = expectParseFailure(body(
                "<Lane name=\"CRITICAL\" window=\"0\"/>"
                        + "<Lane name=\"NORMAL\" windowFactor=\"32\"/>"
                        + "<Lane name=\"BEST_EFFORT\" window=\"32\"/>"));
        assertTrue("报错必须点名 lane 与实际值: " + message,
                message.contains("CRITICAL") && message.contains("0"));
    }

    @Test
    public void missingLaneFailsFast() {
        String message = expectParseFailure(body(
                "<Lane name=\"CRITICAL\" window=\"64\"/>"
                        + "<Lane name=\"NORMAL\" windowFactor=\"32\"/>"));
        assertTrue("报错必须列出缺失的 lane: " + message, message.contains("BEST_EFFORT"));
    }

    @Test
    public void duplicateLaneFailsFast() {
        String message = expectParseFailure(body(
                "<Lane name=\"CRITICAL\" window=\"64\"/>"
                        + "<Lane name=\"CRITICAL\" window=\"32\"/>"
                        + "<Lane name=\"NORMAL\" windowFactor=\"32\"/>"
                        + "<Lane name=\"BEST_EFFORT\" window=\"32\"/>"));
        assertTrue("重复 lane 必须失败: " + message, message.contains("Duplicate"));
    }

    @Test
    public void duplicateTypeFailsFast() {
        String message = expectParseFailure(document(
                "<Type name=\"hot\" cap=\"3\"/><Type name=\"hot\" cap=\"4\"/>"));
        assertTrue("重复类型必须失败: " + message, message.contains("Duplicate"));
        assertTrue(message.contains("hot"));
    }

    @Test
    public void typeCapMustBePositive() {
        String message = expectParseFailure(document("<Type name=\"hot\" cap=\"0\"/>"));
        assertTrue("报错必须解释 0 的后果: " + message, message.contains("永久阻塞"));
        assertTrue(message.contains("hot"));
    }

    @Test
    public void duplicateSingletonNodeFailsFast() {
        String message = expectParseFailure(body(
                "<Common readyQueueCapacity=\"1\"/><Common readyQueueCapacity=\"2\"/>"
                        + "<Lane name=\"CRITICAL\" window=\"64\"/>"
                        + "<Lane name=\"NORMAL\" windowFactor=\"32\"/>"
                        + "<Lane name=\"BEST_EFFORT\" window=\"32\"/>"));
        assertTrue("重复的 <Common> 必须报 Duplicate node: " + message,
                message.contains("Duplicate node <Common>"));
    }

    /**
     * 单例从 classpath 加载。加这条是为了同时验证「真实启动路径能找到配置文件」，
     * 否则上面那些 parse 用例全绿、而真实启动路径仍然找不到配置文件。
     * <p>
     * 自 2026-12-10 起这份配置在 {@code src/main/resources}（随模块发布），
     * 所以这里断言的是<b>发布的那份默认值</b>，不是测试专用副本。
     */
    @Test
    public void singletonLoadsFromClasspath() {
        ActorRuntimeConfig config = ActorRuntimeConfig.getInstance();
        assertNotNull(config);
        assertEquals("默认配置里 CRITICAL 是显式窗口 64；读到别的值说明 classpath 上不是这一份",
                64, config.laneWindow(ActorLane.CRITICAL));
        for (ActorLane lane : ActorLane.registered()) {
            ActorRuntimeConfig.LaneConfig laneConfig = config.laneConfig(lane);
            assertTrue("默认配置必须给每个已登记 lane 声明窗口来源: " + lane,
                    laneConfig.explicitWindow() > 0 || laneConfig.windowFactor() > 0);
        }
        assertTrue("发布的默认配置里不能带 <Type>：它必须对应一个已登记类型，"
                        + "否则消费方照默认值启动就会因为「未匹配的 <Type>」直接失败。实际="
                        + config.typePermitOverrides(),
                config.typePermitOverrides().isEmpty());
    }
}
