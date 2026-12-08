package com.zyd.game.engine.handler;

import static org.junit.Assert.assertEquals;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.zyd.game.engine.GameServerEngine;
import com.zyd.game.engine.config.SystemPropertyKeys;
import com.zyd.game.engine.message.cmd.CmdWireFixture;

/**
 * P0-6 的<b>接线</b>判据：{@code MessageHandlerFactory} 启动 / reload 时，两个 CmdPb 处理器
 * 只触发<b>一次</b>真正的 proto 资源加载。
 *
 * <p>
 * <b>为什么用 {@code claimsThisBatch()} 断言而不是抓日志</b>：本仓库测试树没有日志捕获设施
 * （{@code slf4j-simple} 初始化时就抓住了 {@code System.err}）。而「加载了几次」正是去重的
 * 唯一目的，把它做成可读的计数最直接。
 *
 * <p><b>1:1 敏感性验证</b>：删掉 {@code CmdPbMessageHandler.reloadResource()} 里的
 * {@code tryClaim} 判断（或删掉 {@code MessageHandlerFactory} 的 {@code beginBatch()}），
 * 本用例的期望值 1 会变成 2（前者）或 0（后者）。
 *
 * <p>并发约定：JUnit 默认单线程；系统属性在 {@code @After} 还原。
 */
public class MessageHandlerFactoryProtoDedupeTest {

    private String originalConfigPath;
    private String originalWorkspacePath;
    private String originalProtoDescPath;
    private String originalProtoMappingPath;

    private GameServerEngine engine;

    @Before
    public void saveProperties() {
        originalConfigPath = System.getProperty(SystemPropertyKeys.CONFIG_PATH);
        originalWorkspacePath = System.getProperty(SystemPropertyKeys.WORKSPACE_CONFIG_PATH);
        originalProtoDescPath = System.getProperty(SystemPropertyKeys.PROTO_DESCRIPTOR_SET_PATH);
        originalProtoMappingPath = System.getProperty(SystemPropertyKeys.PROTO_MAPPING_PATH);
    }

    @After
    public void restoreProperties() {
        if (engine != null) {
            engine.getMessageHandlerFactory().rollback();
        }
        restore(SystemPropertyKeys.CONFIG_PATH, originalConfigPath);
        restore(SystemPropertyKeys.WORKSPACE_CONFIG_PATH, originalWorkspacePath);
        restore(SystemPropertyKeys.PROTO_DESCRIPTOR_SET_PATH, originalProtoDescPath);
        restore(SystemPropertyKeys.PROTO_MAPPING_PATH, originalProtoMappingPath);
    }

    private static void restore(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }

    @Test
    public void bothCmdPbHandlersShareOneLoadPerBatch() throws Throwable {
        Path baseDir = Files.createTempDirectory("engine-proto-dedupe-base");
        Path workspaceDir = Files.createTempDirectory("engine-proto-dedupe-workspace");
        Path protoDir = Files.createTempDirectory("engine-proto-dedupe-proto");
        CmdWireFixture.write(protoDir);
        Files.writeString(baseDir.resolve("engine.yaml"), "tcpServerPort: 0" + System.lineSeparator(),
                StandardCharsets.UTF_8);
        System.setProperty(SystemPropertyKeys.CONFIG_PATH, baseDir.toString());
        System.setProperty(SystemPropertyKeys.WORKSPACE_CONFIG_PATH,
                workspaceDir.resolve("workspace.yaml").toString());
        System.setProperty(SystemPropertyKeys.PROTO_DESCRIPTOR_SET_PATH, protoDir.toString());
        System.setProperty(SystemPropertyKeys.PROTO_MAPPING_PATH, protoDir.toString());

        engine = new GameServerEngine();
        engine.getConfig().execute();
        engine.getMessageHandlerFactory().execute();

        assertEquals("启动批次里两个 CmdPb 处理器必须只加载一次（改造前是 2 次）",
                1, engine.protoResourceLoadState().claimsThisBatch());

        // 第二次 reload 是一个新批次：必须重新加载，且仍然只加载一次。
        engine.getMessageHandlerFactory().reload();
        assertEquals("每次 reload 都是新批次，且同一批次内仍然只加载一次",
                1, engine.protoResourceLoadState().claimsThisBatch());
    }
}
