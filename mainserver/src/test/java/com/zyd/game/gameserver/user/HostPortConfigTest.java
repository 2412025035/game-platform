package com.zyd.game.gameserver.user;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.stream.Stream;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.zyd.game.gameserver.config.AppConfig;
import com.zyd.game.gameserver.zone.LocalEndpoint;

/**
 * {@link HostPortConfig} / {@link LocalEndpoint} 的取值守卫：<b>Host:Port 只能来自应用侧配置</b>。
 *
 * <p><b>为什么需要它</b>：这两个值原先读外部引擎门面
 * （{@code ServerEngine.instance.getHost()} / {@code getTCPServerPort()}），而自有引擎下那个门面的
 * {@code inner} 是 {@code null}。现象是登录主路径 NPE ——
 * {@code doRegisterLocal} → {@code UserLocationInfo.getCurrentUserLocation()} → {@code HostPortConfig}，
 * 位置在「用户已建好、会话已置已验证」之后，报错离根因最远。
 * 所以这条断言的价值不在「值对不对」，而在<b>「不经过外部门面也能取到」</b>：
 * 本用例跑在默认构建里、<b>没有启动任何引擎</b>，走门面就会 NPE 而不是返回错值。
 *
 * <p><b>为什么顺带测默认值</b>：缺 {@code TCPSeverPort} 时取 {@code 61234}（与外部侧
 * {@code KeyValueBatchConfig} 的默认值一致）。这条如果不测，某天有人把默认值改成 0，
 * 现象是「心跳写进去的地址是 Host:0、区服显示离线」，同样离根因很远。
 */
public class HostPortConfigTest {

    private String previousConfigPath;

    private String previousWorkspaceConfigPath;

    private Path root;

    @Before
    public void setUp() throws IOException {
        previousConfigPath = System.getProperty(AppConfig.CONFIG_PATH_PROPERTY);
        previousWorkspaceConfigPath = System.getProperty(AppConfig.WORKSPACE_CONFIG_PATH_PROPERTY);
        root = Files.createTempDirectory("host-port-config-test");
    }

    @After
    public void tearDown() throws IOException {
        HostPortConfig.INSTANCE.destroy();
        restore(AppConfig.CONFIG_PATH_PROPERTY, previousConfigPath);
        restore(AppConfig.WORKSPACE_CONFIG_PATH_PROPERTY, previousWorkspaceConfigPath);
        AppConfig.reset();
        deleteRecursively(root);
    }

    @Test
    public void readsHostAndPortFromApplicationConfig() throws IOException {
        use("<Host>10.1.2.3</Host><TCPSeverPort>60201</TCPSeverPort>");

        assertEquals("不经过外部引擎门面也要取得到（否则自有引擎下这里 NPE）",
                "10.1.2.3:60201", HostPortConfig.getHostPort4RequestExecutor());
        assertEquals("Host:Port 只能有一个出处", LocalEndpoint.hostPort(), HostPortConfig.getHostPort4RequestExecutor());
    }

    @Test
    public void initCachesValueAndDestroyClearsIt() throws IOException {
        use("<Host>10.1.2.3</Host><TCPSeverPort>60201</TCPSeverPort>");

        HostPortConfig.INSTANCE.init();
        assertEquals("10.1.2.3:60201", HostPortConfig.INSTANCE.getHostPort());

        HostPortConfig.INSTANCE.destroy();
        assertNull("销毁后必须置空：关服之后还有读取就说明有路径没被生命周期管住", HostPortConfig.INSTANCE.getHostPort());
    }

    @Test
    public void missingPortFallsBackToLegacyDefault() throws IOException {
        use("<Host>10.1.2.3</Host>");

        assertEquals("缺 TCPSeverPort 时与外部侧 KeyValueBatchConfig 的默认值一致（61234）",
                "10.1.2.3:61234", HostPortConfig.getHostPort4RequestExecutor());
    }

    private void use(String keyValueBatchContent) throws IOException {
        Files.writeString(root.resolve(AppConfig.CONFIG_FILE_NAME),
                "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<msConfig><KeyValueBatch>"
                        + keyValueBatchContent + "</KeyValueBatch></msConfig>\n",
                StandardCharsets.UTF_8);
        Files.writeString(root.resolve(AppConfig.WORKSPACE_CONFIG_FILE_NAME),
                "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<msWorkspaceConfig/>\n", StandardCharsets.UTF_8);
        System.setProperty(AppConfig.CONFIG_PATH_PROPERTY, root.toString());
        System.setProperty(AppConfig.WORKSPACE_CONFIG_PATH_PROPERTY, root.toString());
        AppConfig.reload();
    }

    private static void restore(String property, String previousValue) {
        if (previousValue == null) {
            System.clearProperty(property);
        } else {
            System.setProperty(property, previousValue);
        }
    }

    private static void deleteRecursively(Path directory) throws IOException {
        if (directory == null || !Files.exists(directory)) {
            return;
        }
        try (Stream<Path> paths = Files.walk(directory)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // 临时目录删不干净不影响结论。
                }
            });
        }
    }
}
