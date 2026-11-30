package com.zyd.game.engine.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.zyd.game.engine.GameServerEngine;
import com.zyd.game.engine.config.SystemPropertyKeys;
import com.zyd.game.engine.message.cmd.CmdWireFixture;
import com.zyd.game.engine.transport.tcp.TCPNettyEngine;

/**
 * 守住"引擎启动末尾真的做了 actor 模块配置自检"这条接线。
 * <p>
 * <b>为什么需要这条用例</b>：自检本身的判据（配置里有 {@code <Module>}、但没有任何模块登记）
 * 已经有纯函数用例（{@code ModulePermitReporterTest.unmatchedConfiguredModulesAreDetected}），
 * 但那条用例<b>证明不了引擎会调它</b>。而默认配置下"没人调"的后果是：
 * {@code <Module name="ms_sesion">} 这种笔误一个字都不会提示 —— 覆盖不生效、额度仍用
 * {@code Common} 默认值，启动日志的 {@code source=default(Common)} 与"故意没配"逐字一样。
 * <p>
 * <b>为什么断言的是 {@code startupActorConfigAudit()} 而不是日志</b>：本仓库测试树没有日志捕获设施
 * （{@code slf4j-simple} 在初始化时就抓住了 {@code System.err}，事后换流无效）。
 * 引擎把自检结论记在字段上，接线于是变成可断言的：
 * {@code null} = 没跑，空表 = 跑了且没问题。
 * <p>
 * <b>敏感性验证（1:1）</b>：删掉 {@code GameServerEngine.start()} 里那行
 * {@code auditActorModuleConfiguration();} → {@code startRecordsTheAuditResult} 失败
 * （字段停在 {@code null}）。这条用例存在的唯一目的就是让那行删除变成可见的失败。
 * <p>
 * 前置：本用例跑的是<b>完整</b>的 {@code engine.start()}（不是逐个命令 execute），
 * 因为自检挂在命令链跑完之后 —— 只有整条链成功，才可能观察到它。
 */
public class ActorModuleConfigAuditWiringTest {

    private GameServerEngine engine;
    private String originalConfigPath;
    private String originalWorkspacePath;
    private String originalProtoDescPath;
    private String originalProtoMappingPath;

    @Before
    public void prepareConfig() throws Exception {
        originalConfigPath = System.getProperty(SystemPropertyKeys.CONFIG_PATH);
        originalWorkspacePath = System.getProperty(SystemPropertyKeys.WORKSPACE_CONFIG_PATH);
        originalProtoDescPath = System.getProperty(SystemPropertyKeys.PROTO_DESCRIPTOR_SET_PATH);
        originalProtoMappingPath = System.getProperty(SystemPropertyKeys.PROTO_MAPPING_PATH);

        Path baseDir = Files.createTempDirectory("engine-audit-base");
        Path workspaceDir = Files.createTempDirectory("engine-audit-workspace");
        Path protoDir = Files.createTempDirectory("engine-audit-proto");
        // 真的 proto 测试样例：处理器表执行时会启动 CmdPb 处理器，它们要读 proto 资源路径。
        CmdWireFixture.write(protoDir);
        Files.writeString(baseDir.resolve("engine.yaml"), String.join("\n",
                "host: \"127.0.0.1\"",
                "tcpServerPort: 0",
                ""), StandardCharsets.UTF_8);
        Files.writeString(baseDir.resolve("transport.yaml"), String.join("\n",
                "transportEngines:",
                "  - className: \"" + TCPNettyEngine.class.getName() + "\"",
                "    port: 0",
                ""), StandardCharsets.UTF_8);
        System.setProperty(SystemPropertyKeys.CONFIG_PATH, baseDir.toString());
        System.setProperty(SystemPropertyKeys.WORKSPACE_CONFIG_PATH,
                workspaceDir.resolve("workspace.yaml").toString());
        System.setProperty(SystemPropertyKeys.PROTO_DESCRIPTOR_SET_PATH, protoDir.toString());
        System.setProperty(SystemPropertyKeys.PROTO_MAPPING_PATH, protoDir.toString());
    }

    @After
    public void stopEngine() {
        try {
            if (engine != null && engine.isRunning()) {
                engine.shutdown();
            }
        } finally {
            restore(SystemPropertyKeys.CONFIG_PATH, originalConfigPath);
            restore(SystemPropertyKeys.WORKSPACE_CONFIG_PATH, originalWorkspacePath);
            restore(SystemPropertyKeys.PROTO_DESCRIPTOR_SET_PATH, originalProtoDescPath);
            restore(SystemPropertyKeys.PROTO_MAPPING_PATH, originalProtoMappingPath);
        }
    }

    private static void restore(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }

    /**
     * {@code null} 与空表必须能区分：前者是"没查"，后者是"查了、没问题"。
     * 把"没查"读成"没问题"正是这类自检最常见的误用。
     */
    @Test
    public void auditIsNotRunBeforeStart() {
        engine = new GameServerEngine();

        assertNull("还没 start 时自检不该有结论（null = 没跑，空表 = 跑了没问题）",
                engine.startupActorConfigAudit());
    }

    /**
     * 核心断言：完整启动成功后，自检<b>一定跑过</b>（字段非 null），
     * 且引擎随包发布的 {@code actor/actor_runtime.xml} 里没有生效的 {@code <Module>}，
     * 所以结论必须是空表。
     */
    @Test
    public void startRecordsTheAuditResult() {
        engine = new GameServerEngine();

        engine.start();

        assertTrue("前置条件：引擎必须真的起来了，否则观察不到自检", engine.isRunning());
        assertNotNull("启动成功后自检必须跑过（null 表示 GameServerEngine.start() 里那行调用被删了）",
                engine.startupActorConfigAudit());
        assertEquals("engine 随包发布的 actor_runtime.xml 没有生效的 <Module>，自检结论必须是空表",
                java.util.Collections.emptyList(), engine.startupActorConfigAudit());
    }

    /**
     * 结论必须是<b>只读</b>的：调用方拿到它之后不能改坏引擎内部状态。
     */
    @Test
    public void auditResultIsReadOnly() {
        engine = new GameServerEngine();
        engine.start();

        try {
            engine.startupActorConfigAudit().add("注入");
            org.junit.Assert.fail("自检结论必须只读，否则调用方能改坏引擎状态");
        } catch (UnsupportedOperationException expected) {
            // 期望路径
        }
    }
}
