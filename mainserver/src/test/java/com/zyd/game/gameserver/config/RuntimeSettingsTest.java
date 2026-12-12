package com.zyd.game.gameserver.config;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.Properties;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * {@link RuntimeSettings} 的口径：<b>XML 只提供原始值；缺键 / 空白 = 空；成对映射只收非空值</b>。
 *
 * <h2>为什么值得测</h2>
 * 这些值决定可选模块「开不开」：把空白当成值会让模块带着空端口启动，
 * 把缺键当成错误会让「本地没有某个库」变成起不来。两种情况都只在运行期暴露。
 *
 * <h2>怎么造配置</h2>
 * {@code AppConfig} 只认固定文件名（{@code msConfig.xml} / {@code msWorkspaceConfig.xml}），
 * 所以写一个临时目录、指过去、再 {@link AppConfig#reset()}。
 *
 * <h2>敏感性（1:1）</h2>
 * 去掉空白判断 → {@link #blankIsTreatedAsAbsent()} 红；
 * 去掉成对校验 → {@link #oddPairsAreRejected()} 红。
 */
public class RuntimeSettingsTest {

    private Path dir;

    @Before
    public void setUp() throws IOException {
        dir = Files.createTempDirectory("runtime-settings");
        Files.writeString(dir.resolve("msConfig.xml"), "<msConfig><KeyValueBatch>"
                + "<PeerServiceListenPort>60210</PeerServiceListenPort>"
                + "<BlankKey>   </BlankKey>"
                + "</KeyValueBatch></msConfig>");
        Files.writeString(dir.resolve("msWorkspaceConfig.xml"),
                "<msWorkspaceConfig><KeyValueBatch></KeyValueBatch></msWorkspaceConfig>");
        System.setProperty(AppConfig.CONFIG_PATH_PROPERTY, dir.toString());
        System.setProperty(AppConfig.WORKSPACE_CONFIG_PATH_PROPERTY, dir.toString());
        AppConfig.reset();
    }

    @After
    public void tearDown() throws IOException {
        System.clearProperty(AppConfig.CONFIG_PATH_PROPERTY);
        System.clearProperty(AppConfig.WORKSPACE_CONFIG_PATH_PROPERTY);
        AppConfig.reset();
        try (var files = Files.list(dir)) {
            files.forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // 临时文件删不掉不影响断言
                }
            });
        }
        Files.deleteIfExists(dir);
    }

    @Test
    public void oddPairsAreRejected() {
        try {
            RuntimeSettings.fromXml("listenPort");
            org.junit.Assert.fail("成对参数缺一个必须抛：静默丢掉会让「配了没生效」");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("成对"));
        }
    }

    @Test
    public void configuredXmlKeyIsRead() {
        assertEquals(Optional.of("60210"), RuntimeSettings.xmlValue("PeerServiceListenPort"));
    }

    @Test
    public void missingXmlKeyYieldsEmpty() {
        assertEquals("没有这个键 = 空（模块保持不启用）",
                Optional.empty(), RuntimeSettings.xmlValue("NoSuchKeyForRuntimeSettingsTest"));
    }

    @Test
    public void blankIsTreatedAsAbsent() {
        assertEquals("空白值不能变成一个空串配置", Optional.empty(), RuntimeSettings.xmlValue("BlankKey"));
        assertTrue("同理 fromXml 也不收它", RuntimeSettings.fromXml("k", "BlankKey").isEmpty());
    }

    @Test
    public void fromXmlOnlyKeepsPresentKeys() {
        Properties properties = RuntimeSettings.fromXml(
                "listenPort", "PeerServiceListenPort",
                "deadlineMs", "NoSuchKeyForRuntimeSettingsTest");
        assertEquals("60210", properties.getProperty("listenPort"));
        assertFalse("缺的键不出现（调用方据此判定模块未启用）", properties.containsKey("deadlineMs"));
    }

    @Test
    public void unreadableConfigYieldsEmptyInsteadOfFailing() {
        System.setProperty(AppConfig.CONFIG_PATH_PROPERTY, "no-such-dir-" + System.nanoTime());
        AppConfig.reset();
        assertEquals("配置目录不可读时不抢报错（启动链会指名缺哪个文件），只是没有值",
                Optional.empty(), RuntimeSettings.xmlValue("PeerServiceListenPort"));
        assertFalse("同理不能让 fromXml 抛", RuntimeSettings.fromXml("listenPort", "PeerServiceListenPort")
                .containsKey("listenPort"));
    }
}
