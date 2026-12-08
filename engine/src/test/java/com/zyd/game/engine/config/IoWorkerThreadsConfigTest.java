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
 * P1-1：{@code engine.yaml} 的 {@code ioWorkerThreads} 必须被读到，且负数在<b>启动期</b>失败。
 *
 * <h2>它守的是什么</h2>
 * <ul>
 *   <li>默认值 0 = 沿用 {@code ConfigConst.NIO_EVENT_LOOP_THREAD_NUM}（升级不需要改配置）；</li>
 *   <li>正数必须原样读出来并交给共享 event loop 组（接线断言在
 *       {@code TransportEventLoopGroupsTest.explicitWorkerThreadsAreUsedOnFirstCreation}）；</li>
 *   <li>负数必须启动期失败并点名键 —— 静默按 0 处理会让"想调小"的笔误变成"还是旧值"，
 *       而且没有任何提示（与仓库"配了不生效必须可见"的判据一致）。</li>
 * </ul>
 *
 * <p><b>1:1 敏感性验证</b>：删掉 {@code EngineConfig#getIoWorkerThreads()} 里的负数校验，
 * {@link #negativeValueFailsAtStartup()} 失败。
 *
 * <p>并发约定：JUnit 默认单线程；系统属性在 {@code @After} 还原。
 */
public class IoWorkerThreadsConfigTest {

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
        Path baseDir = Files.createTempDirectory("engine-ioworkers-base");
        Path workspaceDir = Files.createTempDirectory("engine-ioworkers-workspace");
        Files.writeString(baseDir.resolve("engine.yaml"), engineYaml, StandardCharsets.UTF_8);
        System.setProperty(SystemPropertyKeys.CONFIG_PATH, baseDir.toString());
        System.setProperty(SystemPropertyKeys.WORKSPACE_CONFIG_PATH,
                workspaceDir.resolve("workspace.yaml").toString());

        GameServerEngine engine = new GameServerEngine();
        engine.getConfig().execute();
        return engine.getConfig();
    }

    @Test
    public void defaultsToZeroWhichMeansBuiltInDefault() throws Throwable {
        EngineConfig config = loadEngineConfig("tcpServerPort: 0" + System.lineSeparator());
        assertEquals("没配 ioWorkerThreads 时必须是 0（沿用内置默认值，行为与改造前一致）",
                0, config.getIoWorkerThreads());
    }

    @Test
    public void explicitValueIsRead() throws Throwable {
        EngineConfig config = loadEngineConfig("ioWorkerThreads: 2" + System.lineSeparator());
        assertEquals("显式配置的 worker 线程数必须原样读出来", 2, config.getIoWorkerThreads());
    }

    @Test
    public void negativeValueFailsAtStartup() throws Throwable {
        EngineConfig config = loadEngineConfig("ioWorkerThreads: -1" + System.lineSeparator());
        try {
            config.getIoWorkerThreads();
            fail("负数必须在启动期失败（静默按 0 会让配置看起来生效了、实际还是旧值）");
        } catch (IllegalStateException expected) {
            assertTrue("报错必须点名键 ioWorkerThreads，实际：" + expected.getMessage(),
                    expected.getMessage().contains("ioWorkerThreads"));
        }
    }
}
