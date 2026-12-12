package com.zyd.game.engine.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.zyd.game.engine.GameServerEngine;
import com.zyd.game.engine.config.SystemPropertyKeys;
import com.zyd.game.engine.util.RuntimeUtil;

/**
 * {@link RuntimeStatusFileCommand} 的回归用例。
 *
 * <h2>它守的三件事</h2>
 * <ol>
 *   <li>只写 {@code pid.txt} / {@code port.txt}，<b>不以工作区目录做实例互斥</b>：
 *       同目录的两个命令都必须能执行（端口是否冲突由传输层 bind 回答）；</li>
 *   <li>状态文件内容是当前 PID 与本次传入的端口；工作区目录不存在时负责创建；</li>
 *   <li>配置了 {@code transportEngines} 时写第一个端点的端口，否则回退到 {@code tcpServerPort}。</li>
 * </ol>
 *
 * <p><b>状态文件不是实例注册表</b>：同目录运行多个实例时，固定文件名由最后写入者覆盖。
 * 本用例不把“两个命令都能执行”解释成“两个进程能同时监听同一端口”。
 *
 * <p>并发约定：JUnit 默认单线程；每个用例使用独立的临时工作区。
 */
public class RuntimeStatusFileCommandTest {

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
    public void commandsSharingWorkspaceDoNotConflictAndStatusFilesShowLastWriter() throws Throwable {
        Path base = Files.createTempDirectory("engine-status-files");
        // 故意使用尚不存在的多级目录：写状态文件前要创建它，避免把目录不存在误报成端口问题。
        Path workspace = base.resolve("runtime").resolve("nested");

        RuntimeStatusFileCommand first = new RuntimeStatusFileCommand(() -> 61234, workspace::toString);
        RuntimeStatusFileCommand second = new RuntimeStatusFileCommand(() -> 61235, workspace::toString);
        first.execute();
        try {
            // 同工作区不再是互斥判据；端口是否冲突与本命令无关，真正的冲突由传输层 bind 报告。
            second.execute();

            assertTrue("工作区目录应被自动创建：" + workspace, Files.isDirectory(workspace));
            assertEquals("port.txt 必须反映最后一次写入的端口（同目录多实例为覆盖语义）",
                    "61235", Files.readString(workspace.resolve("port.txt"), StandardCharsets.UTF_8));
            assertEquals("pid.txt 必须是当前 JVM 的 PID",
                    String.valueOf(RuntimeUtil.getProcessId()),
                    Files.readString(workspace.resolve("pid.txt"), StandardCharsets.UTF_8));
        } finally {
            second.rollback();
            first.rollback();
        }

        // 回滚不删除现场文件：异常退出后仍需要最后一次写入的 PID / 端口用于排查。
        assertEquals("61235", Files.readString(workspace.resolve("port.txt"), StandardCharsets.UTF_8));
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
