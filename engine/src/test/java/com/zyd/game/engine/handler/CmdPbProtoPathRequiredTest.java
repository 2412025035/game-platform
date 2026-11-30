package com.zyd.game.engine.handler;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.zyd.game.engine.GameServerEngine;
import com.zyd.game.engine.config.SystemPropertyKeys;
import com.zyd.game.engine.message.cmd.CmdWireFixture;

/**
 * 守住"CmdPb 处理器缺 proto 资源路径时<b>启动期可见失败</b>"这条决定（2026-10-14，P1）。
 *
 * <p>
 * <b>改造前的现象</b>：{@code protoDescSetPath} / {@code protoMappingPath} 只来自系统属性，
 * 没配就是 {@code null}，一路传到
 * {@code ProtobufDescriptorPool.loadFiles(null)} → {@code new File(null)} → NPE。
 * 堆栈指向 protobuf 包装库，<b>看不出是"少配了一个系统属性"</b>；更糟的是它在
 * {@code MessageHandlerFactory} 的反射创建里被包成 {@code InvocationTargetException}
 * （{@code getMessage()} 为 null），于是控制台上只有一句没有内容的异常。
 * 这是第三个"引擎用任何配置都启动不了"（前两个记在 {@code UnconfiguredComponentsTest}）。
 *
 * <p>
 * <b>为什么选"启动期失败"而不是"打 WARN 跳过加载"</b>：这两个路径是 CmdPb 的<b>前置条件</b>
 * （启动脚本本来就要注入，见 {@code windowbench} 的 {@code RunOwnEngineBaseline}）。
 * 静默跳过会让服务端起得来、但所有 CmdPb 请求都处理不了 —— 那比"起不来"难查得多。
 * 所以本用例守的是<b>相反</b>的方向：{@code UnconfiguredComponentsTest} 守"未配置也要能过"，
 * 本类守"未配置<b>必须</b>失败，且失败信息要点名"。
 *
 * <p>
 * <b>敏感性验证（1:1，实测）</b>：把 {@code CmdPbMessageHandler.requireProtoPathsConfigured} 的调用
 * 去掉（回到"直接把 null 传给 loadFiles"）→ 第 1、2 条失败，且失败信息变成
 * {@code InvocationTargetException}（消息为 null），正是要避免的那种"看不出原因"。
 * 把 {@code MessageHandlerFactory.createInstance} 的
 * {@code catch (InvocationTargetException)} 去掉 → 同样两条失败。
 *
 * <p>
 * <b>并发约定</b>：JUnit 默认单线程；每个用例各自建一个引擎实例（{@code Command} 只能执行一次），
 * 系统属性在 {@code @After} 里还原。不启动整条命令链（那会绑端口并关掉进程级 actor runtime）。
 */
public class CmdPbProtoPathRequiredTest {

    private String originalConfigPath;
    private String originalWorkspacePath;
    private String originalProtoDescPath;
    private String originalProtoMappingPath;

    @Before
    public void saveProperties() {
        originalConfigPath = System.getProperty(SystemPropertyKeys.CONFIG_PATH);
        originalWorkspacePath = System.getProperty(SystemPropertyKeys.WORKSPACE_CONFIG_PATH);
        originalProtoDescPath = System.getProperty(SystemPropertyKeys.PROTO_DESCRIPTOR_SET_PATH);
        originalProtoMappingPath = System.getProperty(SystemPropertyKeys.PROTO_MAPPING_PATH);
    }

    @After
    public void restoreProperties() {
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

    /** 两个都没配 → 启动期失败，且消息里<b>同时</b>列出两个键。 */
    @Test
    public void missingBothProtoPathsFailsAtStartupAndNamesBothKeys() throws Throwable {
        System.clearProperty(SystemPropertyKeys.PROTO_DESCRIPTOR_SET_PATH);
        System.clearProperty(SystemPropertyKeys.PROTO_MAPPING_PATH);

        IllegalStateException failure = startHandlerFactoryExpectingFailure();

        String message = String.valueOf(failure.getMessage());
        assertTrue("失败消息必须点名缺的键（两个都缺就列出两个），实际=" + message,
                message.contains("未配置：[" + SystemPropertyKeys.PROTO_DESCRIPTOR_SET_PATH + ", "
                        + SystemPropertyKeys.PROTO_MAPPING_PATH + "]"));
    }

    /** 只缺一个 → 只列出缺的那个（别让运维在"到底缺几个"上猜）。 */
    @Test
    public void missingOnlyMappingPathNamesOnlyThatKey() throws Throwable {
        Path emptyDir = Files.createTempDirectory("xtpb-proto-desc-only");
        System.setProperty(SystemPropertyKeys.PROTO_DESCRIPTOR_SET_PATH, emptyDir.toString());
        System.clearProperty(SystemPropertyKeys.PROTO_MAPPING_PATH);

        IllegalStateException failure = startHandlerFactoryExpectingFailure();

        String message = String.valueOf(failure.getMessage());
        assertTrue("只缺映射表时只列出它，实际=" + message,
                message.contains("未配置：[" + SystemPropertyKeys.PROTO_MAPPING_PATH + "]"));
    }

    /**
     * 配齐 → 正常启动；管理命令走的热重载路径也必须安全。
     * <p>
     * 这里用的是<b>真的</b>测试样例（{@link CmdWireFixture}：描述符集 + cmd 映射），不是空目录 ——
     * 空目录只能证明"加载这一跳不抛异常"，证明不了路径被真的用上。装池后显式自检，
     * 把"配齐了"从"没抛异常"变成"池里真的查得到"。
     */
    @Test
    public void configuredProtoPathsStartTheFactoryAndReloadIsSafe() throws Throwable {
        Path protoDir = Files.createTempDirectory("xtpb-proto-configured");
        CmdWireFixture.write(protoDir);
        System.setProperty(SystemPropertyKeys.PROTO_DESCRIPTOR_SET_PATH, protoDir.toString());
        System.setProperty(SystemPropertyKeys.PROTO_MAPPING_PATH, protoDir.toString());

        MessageHandlerFactory factory = newHandlerFactory();
        factory.execute();
        assertNotNull("配齐路径后无序号 CmdPb 处理器必须被创建",
                factory.getCmdPbWithoutSeqMessageHandler());
        assertNotNull("配齐路径后带序号 CmdPb 处理器必须被创建",
                factory.getCmdPbWithSeqMessageHandler());
        // 管理命令（AdminMessageHandler）走的就是这条热重载路径
        ResourceReloadReport report = factory.reload();
        assertTrue("配齐路径时重载必须全部成功，实际=" + report.summary(), report.isSuccess());
        assertTrue("摘要要报出参与的处理器个数（GM 看到的是这一行）：" + report.summary(),
                report.summary().startsWith("handlers=") && !report.summary().contains("handlers=0"));
        // 两个进程级池里必须真的查得到测试样例的条目（否则"配齐了"只是"没抛异常"）
        CmdWireFixture.requireLoaded();
        factory.rollback();
    }

    /** 启动处理器表，期望它在<b>启动期</b>以可见的异常失败（不是 NPE、不是包装异常）。 */
    private IllegalStateException startHandlerFactoryExpectingFailure() throws Throwable {
        MessageHandlerFactory factory = newHandlerFactory();
        try {
            factory.execute();
        } catch (IllegalStateException e) {
            return e;
        }
        fail("未配 proto 资源路径时必须在启动期失败，而不是留到运行时"
                + "（旧行为：loadFiles(null) → new File(null) → NPE，看不出是少配了系统属性）");
        throw new AssertionError("unreachable");
    }

    /** 一个只跑了配置阶段的引擎上的处理器工厂（构造期不建处理器，执行才建）。 */
    private static MessageHandlerFactory newHandlerFactory() throws Throwable {
        Path baseDir = Files.createTempDirectory("xtpb-proto-base");
        Path workspaceDir = Files.createTempDirectory("xtpb-proto-workspace");
        System.setProperty(SystemPropertyKeys.CONFIG_PATH, baseDir.toString());
        System.setProperty(SystemPropertyKeys.WORKSPACE_CONFIG_PATH,
                workspaceDir.resolve("workspace.yaml").toString());

        GameServerEngine engine = new GameServerEngine();
        engine.getConfig().execute();
        return engine.getMessageHandlerFactory();
    }
}
