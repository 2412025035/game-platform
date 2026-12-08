package com.zyd.game.engine.core;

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
import com.zyd.game.engine.config.SystemPropertyKeys;

/**
 * P0-7：防重复启动改为<b>工作区文件锁</b>，且状态文件里的端口反映真实端点。
 *
 * <h2>它守的三件事</h2>
 * <ol>
 *   <li>同一工作区的第二个实例必须在启动期失败（过去靠绑 {@code tcpServerPort} 探测，
 *       配了 {@code transportEngines} 或 {@code port: 0} 时形同虚设）；</li>
 *   <li>释放之后同一个工作区可以再次启动（重启路径不能被自己的锁挡住）；</li>
 *   <li>不同工作区即使配置了同一个端口也互不冲突 —— 端口冲突由传输层在 bind 时报告。</li>
 * </ol>
 *
 * <p><b>1:1 敏感性验证</b>：把 {@code acquireLock} 改成恒返回（不加锁），
 * {@link #secondInstanceOnSameWorkspaceFailsAndReleaseAllowsRestart()} 失败。
 *
 * <p>并发约定：JUnit 默认单线程；每个用例用独立的临时工作区。
 */
public class AvoidMultipleStartupTest {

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

    @Test
    public void secondInstanceOnSameWorkspaceFailsAndReleaseAllowsRestart() throws Throwable {
        Path workspace = Files.createTempDirectory("engine-guard-lock");

        AvoidMultipleStartup first = new AvoidMultipleStartup(() -> 61234, workspace::toString);
        first.execute();
        try {
            AvoidMultipleStartup second = new AvoidMultipleStartup(() -> 61234, workspace::toString);
            try {
                second.execute();
                fail("同一工作区的第二个实例必须启动期失败（工作区文件锁只允许一个持有者）");
            } catch (IllegalStateException e) {
                assertTrue("异常必须点名锁文件与工作区：" + e.getMessage(),
                        e.getMessage().contains(AvoidMultipleStartup.LOCK_FILE_NAME));
            }
        } finally {
            first.rollback();
        }

        // 释放之后必须能重新启动（"重启"路径不能被上一次自己的锁挡住）
        AvoidMultipleStartup restarted = new AvoidMultipleStartup(() -> 61234, workspace::toString);
        try {
            restarted.execute();
        } finally {
            restarted.rollback();
        }
    }

    @Test
    public void differentWorkspacesDoNotConflictEvenWithSameConfiguredPort() throws Throwable {
        Path workspaceA = Files.createTempDirectory("engine-guard-lock-a");
        Path workspaceB = Files.createTempDirectory("engine-guard-lock-b");

        AvoidMultipleStartup first = new AvoidMultipleStartup(() -> 61234, workspaceA::toString);
        AvoidMultipleStartup second = new AvoidMultipleStartup(() -> 61234, workspaceB::toString);
        first.execute();
        try {
            // 端口相同没关系：本类不再按端口判断；端口冲突由 TransportManager 在 bind 时报告。
            second.execute();
        } finally {
            second.rollback();
            first.rollback();
        }
    }

    @Test
    public void statusPortPrefersFirstConfiguredEndpoint() throws Throwable {
        Path baseDir = Files.createTempDirectory("engine-guard-port-base");
        Path workspaceDir = Files.createTempDirectory("engine-guard-port-workspace");
        Files.writeString(baseDir.resolve("engine.yaml"), "tcpServerPort: 60000" + System.lineSeparator(),
                StandardCharsets.UTF_8);
        Files.writeString(baseDir.resolve("transport.yaml"), String.join(System.lineSeparator(),
                "transportEngines:",
                "  - className: \"com.zyd.game.engine.transport.tcp.TCPNettyEngine\"",
                "    port: 61234",
                "  - className: \"com.zyd.game.engine.transport.websocket.WebSocketNettyEngine\"",
                "    port: 61235",
                ""), StandardCharsets.UTF_8);
        System.setProperty(SystemPropertyKeys.CONFIG_PATH, baseDir.toString());
        System.setProperty(SystemPropertyKeys.WORKSPACE_CONFIG_PATH,
                workspaceDir.resolve("workspace.yaml").toString());

        GameServerEngine engine = new GameServerEngine();
        engine.getConfig().execute();

        assertEquals("配了 transportEngines 时，状态文件必须写第一个端点的端口（tcpServerPort 不生效）",
                61234, engine.getConfig().statusPortForStatusFile());
    }

    @Test
    public void statusPortFallsBackToTcpServerPortWithoutEndpoints() throws Throwable {
        Path baseDir = Files.createTempDirectory("engine-guard-fallback-base");
        Path workspaceDir = Files.createTempDirectory("engine-guard-fallback-workspace");
        Files.writeString(baseDir.resolve("engine.yaml"), "tcpServerPort: 60001" + System.lineSeparator(),
                StandardCharsets.UTF_8);
        System.setProperty(SystemPropertyKeys.CONFIG_PATH, baseDir.toString());
        System.setProperty(SystemPropertyKeys.WORKSPACE_CONFIG_PATH,
                workspaceDir.resolve("workspace.yaml").toString());

        GameServerEngine engine = new GameServerEngine();
        engine.getConfig().execute();

        assertEquals("没配 transportEngines 时与改造前一致：用 tcpServerPort",
                60001, engine.getConfig().statusPortForStatusFile());
    }
}
