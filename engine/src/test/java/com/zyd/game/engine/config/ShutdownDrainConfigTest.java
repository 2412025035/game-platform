package com.zyd.game.engine.config;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.zyd.game.engine.GameServerEngine;

/**
 * P2-2：{@code engine.yaml} 的 {@code shutdownDrainTimeoutMS} 必须被读到，且负数在启动期失败。
 *
 * <p>1:1 敏感性验证：删掉 {@code EngineConfig#getShutdownDrainTimeoutMS()} 的负数校验，
 * {@link #negativeValueFailsAtStartup()} 失败。
 *
 * <p>并发约定：JUnit 默认单线程；系统属性在 {@code @After} 还原。
 */
public class ShutdownDrainConfigTest {

    private String originalConfigPath;
    private String originalWorkspacePath;

    @Before
    public void saveProperties() {
        originalConfigPath = System.getProperty(SystemPropertyKeys.CONFIG_PATH);
        originalWorkspacePath = System.getProperty(SystemPropertyKeys.WORKSPACE_CONFIG_PATH);
    }

    @After
    public void restoreProperties() {
        restore(SystemPropertyKeys.CONFIG_PATH, originalConfigPath);
        restore(SystemPropertyKeys.WORKSPACE_CONFIG_PATH, originalWorkspacePath);
    }

    private static void restore(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }

    private static EngineConfig loadEngineConfig(String engineYaml) throws Throwable {
        Path baseDir = Files.createTempDirectory("engine-drain-config-base");
        Path workspaceDir = Files.createTempDirectory("engine-drain-config-workspace");
        Files.writeString(baseDir.resolve("engine.yaml"), engineYaml, StandardCharsets.UTF_8);
        System.setProperty(SystemPropertyKeys.CONFIG_PATH, baseDir.toString());
        System.setProperty(SystemPropertyKeys.WORKSPACE_CONFIG_PATH,
                workspaceDir.resolve("workspace.yaml").toString());

        GameServerEngine engine = new GameServerEngine();
        engine.getConfig().execute();
        return engine.getConfig();
    }

    @Test
    public void defaultsToZeroWhichMeansImmediateShutdown() throws Throwable {
        EngineConfig config = loadEngineConfig("tcpServerPort: 0" + System.lineSeparator());
        assertEquals("没配时必须是 0（立即停服，与改造前一致）", 0, config.getShutdownDrainTimeoutMS());
    }

    @Test
    public void explicitValueIsRead() throws Throwable {
        EngineConfig config = loadEngineConfig("shutdownDrainTimeoutMS: 3000" + System.lineSeparator());
        assertEquals(3000, config.getShutdownDrainTimeoutMS());
    }

    @Test
    public void negativeValueFailsAtStartup() throws Throwable {
        EngineConfig config = loadEngineConfig("shutdownDrainTimeoutMS: -1" + System.lineSeparator());
        try {
            config.getShutdownDrainTimeoutMS();
            fail("负数必须在启动期失败（静默按 0 处理会让「想等 5 秒」的笔误变成「立刻断」）");
        } catch (IllegalStateException expected) {
            assertTrue("报错必须点名键 shutdownDrainTimeoutMS，实际：" + expected.getMessage(),
                    expected.getMessage().contains("shutdownDrainTimeoutMS"));
        }
    }
}
