package com.zyd.game.engine.extension;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.zyd.game.engine.GameServerEngine;
import com.zyd.game.engine.api.extension.Extension;
import com.zyd.game.engine.config.SystemPropertyKeys;

/**
 * P0-4：扩展加载在启动期 <b>fail-fast</b>，且异常必须带定位（id / 类名 / 根因）。
 *
 * <h2>它守的是什么</h2>
 * 过去 {@code ExtensionManager._beforeExecuteOnce} 在循环里 catch 掉扩展构造异常，
 * 只打一条 error 就继续 —— 于是服务照常启动，但发往该扩展的 {@code cmd} 全部
 * 「查无处理器」，失败模式是<b>业务静默不可用</b>，而启动日志看起来一切正常。
 * 现在构造失败让整条命令链失败（{@code GameServerEngine.start()} 的 catch 会回滚）。
 * <p>
 * 同时守第二条：{@code InvocationTargetException} 的 {@code getMessage()} 是 {@code null}，
 * 不拆包的话控制台上只剩一句没有内容的异常（与 {@code MessageHandlerFactory} 修过的是同一个坑）。
 *
 * <p><b>1:1 敏感性验证</b>：把 {@code _beforeExecuteOnce} 的循环改回「catch 后只打日志」，
 * {@link #missingExtensionClassFailsTheStartup()} 会因为「没有异常」而失败。
 *
 * <p>并发约定：JUnit 默认单线程；只改系统属性并在 {@code @After} 还原。
 */
public class ExtensionManagerStartupFailFastTest {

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

    private GameServerEngine prepareEngine(String extensionClassName) throws Throwable {
        Path baseDir = Files.createTempDirectory("engine-extension-failfast-base");
        Path workspaceDir = Files.createTempDirectory("engine-extension-failfast-workspace");
        Files.writeString(baseDir.resolve("extension.yaml"), String.join(System.lineSeparator(),
                "extensionFactory:",
                "  extensions:",
                "    - id: 42",
                "      className: \"" + extensionClassName + "\"",
                ""), StandardCharsets.UTF_8);
        System.setProperty(SystemPropertyKeys.CONFIG_PATH, baseDir.toString());
        System.setProperty(SystemPropertyKeys.WORKSPACE_CONFIG_PATH,
                workspaceDir.resolve("workspace.yaml").toString());

        GameServerEngine engine = new GameServerEngine();
        engine.getConfig().execute();
        return engine;
    }

    @Test
    public void missingExtensionClassFailsTheStartup() throws Throwable {
        GameServerEngine engine = prepareEngine("com.zyd.game.engine.extension.NoSuchExtension");
        try {
            engine.getExtensionManager().execute();
            fail("扩展类不存在时必须启动期失败（过去只打日志，服务照常起来但该扩展的 cmd 全部失效）");
        } catch (IllegalStateException e) {
            String message = String.valueOf(e.getMessage());
            assertTrue("异常必须点名扩展 id：" + message, message.contains("42"));
            assertTrue("异常必须点名类名：" + message, message.contains("NoSuchExtension"));
        }
    }

    @Test
    public void constructorFailureKeepsTheRootCause() throws Throwable {
        GameServerEngine engine = prepareEngine(ThrowingExtension.class.getName());
        try {
            engine.getExtensionManager().execute();
            fail("扩展构造器抛异常时必须启动期失败");
        } catch (IllegalStateException e) {
            String message = String.valueOf(e.getMessage());
            assertTrue("异常必须点名类名：" + message, message.contains(ThrowingExtension.class.getName()));
            assertTrue("异常必须点名扩展 id：" + message, message.contains("42"));
            assertNotNull("必须把反射包装拆开、保留根因（否则控制台只有一句没有内容的异常）", e.getCause());
            assertEquals("boom-from-constructor", e.getCause().getMessage());
        }
    }

    /** 构造器直接抛异常的扩展；名字出现在异常消息里。 */
    public static class ThrowingExtension extends Extension {

        public ThrowingExtension(int id) {
            super(id);
            throw new IllegalStateException("boom-from-constructor");
        }

        @Override
        public void init() {
        }

        @Override
        public void destroy() {
        }
    }

    @Test
    public void duplicateExtensionIdFailsClosedInsteadOfSilentlyDeduping() throws Throwable {
        Path baseDir = Files.createTempDirectory("engine-extension-duplicate-id");
        Path workspaceDir = Files.createTempDirectory("engine-extension-duplicate-workspace");
        Files.writeString(baseDir.resolve("extension.yaml"), String.join(System.lineSeparator(),
                "extensionFactory:",
                "  extensions:",
                "    - id: 42",
                "      className: \"" + ThrowingExtension.class.getName() + "\"",
                "    - id: 42",
                "      className: \"" + ExtensionManagerStartupFailFastTest.class.getName() + "\"",
                ""), StandardCharsets.UTF_8);
        System.setProperty(SystemPropertyKeys.CONFIG_PATH, baseDir.toString());
        System.setProperty(SystemPropertyKeys.WORKSPACE_CONFIG_PATH,
                workspaceDir.resolve("workspace.yaml").toString());

        GameServerEngine engine = new GameServerEngine();
        engine.getConfig().execute();
        try {
            engine.getExtensionManager().execute();
            fail("重复 extension id 必须启动期失败，不能静默保留第一行、忽略第二行");
        } catch (IllegalStateException e) {
            assertTrue("异常必须点名重复 id：" + e.getMessage(),
                    String.valueOf(e.getMessage()).contains("42"));
        }
    }
}
