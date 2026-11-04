package com.zyd.game.actor.pool;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static com.zyd.game.actor.pool.Throws.assertThrows;
import static org.junit.Assert.assertTrue;

/**
 * {@code <Module>} 覆盖（按模块分配并发额度）的回归。我按"正常解析 + 三种必须失败"两组来写。
 * <p>
 * 这条能力的存在理由：{@code Common.moduleMaxConcurrentTasks} 是<b>所有模块共用的一个值</b>，
 * 而各模块的服务时长与到达率可以差一个数量级。没有覆盖时，唯一的调参手段是"把所有人一起调大/调小"。
 * <p>
 * 用例刻意覆盖两类：
 * <ul>
 *   <li><b>正常解析</b>：覆盖生效、未覆盖的模块跟着默认值、来源可区分；</li>
 *   <li><b>必须失败</b>：缺 name、额度 &lt; 1、同名重复 —— 这三种都不会当场报错，
 *       而是表现为"流量不均/某个模块卡住"，所以必须在加载期直接拒绝。</li>
 * </ul>
 */
public class ActorRuntimeConfigModuleOverrideTest {

    private static final String BASE = """
            <?xml version="1.0" encoding="UTF-8"?>
            <ActorRuntimeConfig>
                <Common readyQueueCapacity="65536" moduleMaxConcurrentTasks="128"
                        windowFactor="32"/>
                <Global maxConcurrentTasks="0" maxMessagesPerSchedule="24" mailboxCapacity="2048"/>
                <Sworn maxConcurrentTasks="0" maxMessagesPerSchedule="24" mailboxCapacity="1024"/>
                %s
            </ActorRuntimeConfig>
            """;

    @Test
    public void overrideWinsForListedModuleAndDefaultAppliesToOthers() throws Exception {
        ActorRuntimeConfig config = parse("""
                <Module name="sworn_user" maxConcurrentTasks="96"/>
                <Module name="sworn_team" maxConcurrentTasks="32"/>
                """);

        assertEquals("被覆盖的模块要用覆盖值", 96, config.moduleMaxConcurrentTasks("sworn_user"));
        assertEquals("另一个覆盖同样生效", 32, config.moduleMaxConcurrentTasks("sworn_team"));
        assertEquals("没列出的模块跟着 Common 默认值", 128, config.moduleMaxConcurrentTasks("sworn_global"));
        assertEquals("未知模块名也要给默认值，不能抛异常（模块可能后注册）",
                128, config.moduleMaxConcurrentTasks("not-registered-yet"));
        assertEquals("null 模块名同样退化为默认值", 128, config.moduleMaxConcurrentTasks(null));

        assertEquals("override(<Module>)", config.modulePermitSource("sworn_user"));
        assertEquals("default(Common)", config.modulePermitSource("sworn_global"));
        assertEquals("两种来源必须能区分：报告里 default 才代表'还没调过'",
                Map.of("sworn_user", 96, "sworn_team", 32), config.modulePermitOverrides());
    }

    @Test
    public void declarationOrderIsKeptForReporting() throws Exception {
        ActorRuntimeConfig config = parse("""
                <Module name="c" maxConcurrentTasks="3"/>
                <Module name="a" maxConcurrentTasks="1"/>
                <Module name="b" maxConcurrentTasks="2"/>
                """);

        assertEquals("覆盖表要按 XML 里的声明顺序（报告与配置对照），而不是哈希顺序",
                java.util.List.of("c", "a", "b"),
                new java.util.ArrayList<>(config.modulePermitOverrides().keySet()));
    }

    @Test
    public void missingModuleElementsMeanNoOverride() throws Exception {
        ActorRuntimeConfig config = parse("");
        assertTrue("没有 <Module> 时覆盖表为空", config.modulePermitOverrides().isEmpty());
        assertEquals(128, config.moduleMaxConcurrentTasks("sworn_user"));
        assertEquals("default(Common)", config.modulePermitSource("sworn_user"));
    }

    @Test
    public void moduleWithoutNameFailsFast() {
        IllegalStateException error = assertThrows(IllegalStateException.class, () -> parse("""
                <Module maxConcurrentTasks="64"/>
                """));
        assertTrue("报错要说清缺的是 name: " + error.getMessage(),
                error.getMessage().contains("name"));
    }

    @Test
    public void modulePermitBelowOneFailsFast() {
        IllegalStateException error = assertThrows(IllegalStateException.class, () -> parse("""
                <Module name="sworn_user" maxConcurrentTasks="0"/>
                """));
        assertTrue("额度 0 会让该模块所有消息永久阻塞，必须加载期就拒绝: " + error.getMessage(),
                error.getMessage().contains("sworn_user"));
    }

    @Test
    public void duplicateModuleFailsFast() {
        IllegalStateException error = assertThrows(IllegalStateException.class, () -> parse("""
                <Module name="sworn_user" maxConcurrentTasks="32"/>
                <Module name="sworn_user" maxConcurrentTasks="96"/>
                """));
        assertTrue("重复声明会让'配了两个值'变成谜题，必须拒绝: " + error.getMessage(),
                error.getMessage().contains("sworn_user"));
    }

    private static ActorRuntimeConfig parse(String moduleElements) throws Exception {
        String xml = BASE.formatted(moduleElements);
        return ActorRuntimeConfig.parse(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
    }
}