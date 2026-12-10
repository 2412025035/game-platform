package com.zyd.game.crossserver;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import org.junit.Test;

/**
 * 守 {@code actor/actor_runtime.xml} 真的在 classpath 上、且能被运行时解析。
 *
 * <p><b>为什么值得一条用例</b>：这条资源缺失时构建全绿、所有单元用例全绿，
 * 只有真起一次跨服进程才会抛「Actor runtime config not found」——
 * 而那时已经在部署现场了（2026-12-10 端到端用例第一次跑就撞上）。
 * 同一条守卫也防「有人为了让构建过而删掉这份文件」。
 */
public class ActorRuntimeResourceTest {

    private static final String RESOURCE = "actor/actor_runtime.xml";

    @Test
    public void runtimeConfigShouldBeOnClasspath() {
        assertNotNull("classpath 上缺 " + RESOURCE + "：跨服进程会在构造宿主时就启动失败"
                + "（actor-virtual 按约定不提供默认配置，谁用谁提供）",
                Thread.currentThread().getContextClassLoader().getResource(RESOURCE));
    }

    @Test
    public void runtimeConfigShouldParseViaTheRealLoader() {
        // 用运行时同一个入口解析，而不是自己再写一个 XML 断言：
        // 自写断言只能证明「格式没坏」，证明不了「框架认这份文件」。
        assertNotNull("运行时配置加载失败（文件存在但结构不被接受）：见控制台异常",
                com.zyd.game.actor.ActorRuntimeConfig.getInstance());
    }

    @Test
    public void runtimeConfigShouldDeclareEveryLane() throws Exception {
        try (InputStream in = Thread.currentThread().getContextClassLoader().getResourceAsStream(RESOURCE)) {
            assertNotNull(in);
            String text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            for (String lane : java.util.List.of("CRITICAL", "NORMAL", "BEST_EFFORT")) {
                assertTrue("必须声明 lane " + lane + "：新版解析器要求每个 lane 都有窗口来源，"
                        + "缺一个就启动失败（窗口退化为 0 会让该 lane 的消息永久阻塞）",
                        text.contains("name=\"" + lane + "\""));
            }
            assertTrue("window 与 windowFactor 必须二选一（同时写会被当成配置错误）",
                    text.contains("windowFactor=\"32\""));
        }
    }
}
