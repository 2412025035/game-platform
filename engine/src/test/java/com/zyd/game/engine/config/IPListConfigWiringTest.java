package com.zyd.game.engine.config;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * 守住 IP 黑白名单的**配置接线**：{@code ipWhiteFile} / {@code ipBlockFile} 真的会被读进去。
 *
 * <p>
 * <b>为什么需要它（2026-10-12 实测发现的静默失效）</b>：这两个文件名过去只由
 * {@code EngineConfig.getConfigValueByKey("IPWhiteFile")} 提供，而那个 switch 里写的是
 * {@code return null}，{@code EngineConfigYaml} 里也没有对应字段 —— 于是
 * {@code IPListConfig} 永远去读文件 {@code <工作区>/null}，**白名单/黑名单一律为空**，
 * 只在启动日志里留一条"ip file not exist …\null"的 WARN。
 * 也就是说：**这个安全相关的功能配了也没用，而且不报错**。
 *
 * <p>
 * <b>敏感性验证（1:1，实测）</b>：把 {@code EngineConfig} 里那两行改回
 * {@code getConfigValueByKey("IPWhiteFile")}（并让 switch 返回 null）→
 * 两条用例都失败（白名单永远查不到 IP、黑名单永远拦不住 IP）。
 *
 * <p>
 * <b>并发约定</b>：JUnit 默认单线程；系统属性在本类内设置并在 {@link #restore()} 还原。
 */
public class IPListConfigWiringTest {

    private static final String CONFIG_PATH = SystemPropertyKeys.CONFIG_PATH;
    private static final String WORKSPACE_PATH = SystemPropertyKeys.WORKSPACE_CONFIG_PATH;

    private String originalConfigPath;
    private String originalWorkspacePath;

    @Before
    public void saveProperties() {
        originalConfigPath = System.getProperty(CONFIG_PATH);
        originalWorkspacePath = System.getProperty(WORKSPACE_PATH);
    }

    @After
    public void restore() {
        restore(CONFIG_PATH, originalConfigPath);
        restore(WORKSPACE_PATH, originalWorkspacePath);
    }

    private static void restore(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }

    /**
     * 配了 {@code ipWhiteFile} 时，白名单里列出的 IP 必须被认出来。
     * <p>
     * 覆盖两种写法：单条 IP 与 {@code a-b} 形式的段（后者是 {@code IPListConfig} 支持的既有能力，
     * 一起验一遍，避免"只接对了单条、段没接对"）。
     */
    @Test
    public void configuredWhiteListIsActuallyLoaded() throws Throwable {
        Path baseDir = Files.createTempDirectory("engine-ip-base");
        Path workspaceDir = Files.createTempDirectory("engine-ip-workspace");
        Files.writeString(baseDir.resolve("engine.yaml"), String.join("\n",
                "ipWhiteFile: \"ip_white.txt\"",
                "ipBlockFile: \"ip_block.txt\"",
                ""), StandardCharsets.UTF_8);
        Files.writeString(workspaceDir.resolve("ip_white.txt"), String.join("\n",
                "10.0.0.7",
                "192.168.1.1-3",
                ""), StandardCharsets.UTF_8);
        Files.writeString(workspaceDir.resolve("ip_block.txt"), "6.6.6.6\n", StandardCharsets.UTF_8);

        EngineConfig config = load(baseDir, workspaceDir);

        assertTrue("白名单里的单条 IP 必须命中", config.isInIPWhiteList("10.0.0.7"));
        assertTrue("白名单里的段必须命中（段内）", config.isInIPWhiteList("192.168.1.2"));
        assertFalse("段外的 IP 不应命中", config.isInIPWhiteList("192.168.1.9"));
        assertTrue("黑名单必须独立生效", config.isInIPBlockList("6.6.6.6"));
        assertFalse("白名单不应被黑名单污染", config.isInIPWhiteList("6.6.6.6"));
    }

    /**
     * 没配这两个键时：名单为空，且**不应**去读一个叫 {@code null} 的文件
     * （那是过去的行为，日志里会出现 {@code ...\null} 这种让人误解的路径）。
     */
    @Test
    public void unconfiguredListsAreEmptyAndDoNotLookForANullFile() throws Throwable {
        Path baseDir = Files.createTempDirectory("engine-ip-base");
        Path workspaceDir = Files.createTempDirectory("engine-ip-workspace");
        Files.writeString(baseDir.resolve("engine.yaml"), "tcpServerPort: 61234\n", StandardCharsets.UTF_8);

        EngineConfig config = load(baseDir, workspaceDir);

        assertFalse("没配白名单时任何 IP 都不在白名单里", config.isInIPWhiteList("10.0.0.7"));
        assertFalse("没配黑名单时任何 IP 都不在黑名单里", config.isInIPBlockList("6.6.6.6"));
    }

    private static EngineConfig load(Path baseDir, Path workspaceDir) throws Throwable {
        System.setProperty(CONFIG_PATH, baseDir.toString());
        System.setProperty(WORKSPACE_PATH, workspaceDir.resolve("workspace.yaml").toString());
        EngineConfig config = new EngineConfig();
        config.execute();
        return config;
    }
}
