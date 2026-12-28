package com.zyd.game.loginserver.zone;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Properties;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import com.zyd.game.jdbc.DriverManagerDataSource;
import com.zyd.game.loginserver.LoginProperties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 对<b>真实资源库</b>的只读集成用例：证明 {@link ResourceZoneLoader} 的 SQL 与真实表结构对得上。
 *
 * <h2>怎么跑（缺省跳过）</h2>
 * {@code -Dplatform.db.properties=<仓库外的 properties>}（含 {@code url} / {@code user} / {@code password}），
 * 与 {@code ZoneUserSeqGeneratorRealDbTest} 同一约定。用例把 URL 的库名换成 {@code resource}。
 *
 * <p><b>只读</b>：本用例只执行 {@code SELECT}，不建表、不写、不改任何行。
 * 读的是真实目录，所以不断言具体区服，只断言「能读出来、结构自洽」。
 */
class ResourceZoneLoaderRealDbTest {

    private static final String PROPERTY = "platform.db.properties";

    private static ResourceZoneLoader loader;

    @BeforeAll
    static void setUp() {
        String path = System.getProperty(PROPERTY);
        if (path == null || path.isBlank()) {
            throw new IllegalStateException("未提供 -D" + PROPERTY + "，真实库用例不再跳过；"
                    + "默认请通过 mvn test 运行（Surefire 会注入本机开发配置）");
        }
        if (!Files.isRegularFile(Path.of(path))) {
            throw new IllegalStateException("properties 文件不存在：" + path);
        }
        Properties props = new Properties();
        try (InputStream in = Files.newInputStream(Path.of(path))) {
            props.load(in);
        } catch (Exception e) {
            throw new IllegalStateException("读取 " + path + " 失败", e);
        }
        String driver = props.getProperty("driver", "org.mariadb.jdbc.Driver");
        if (driver == null || driver.isBlank()) {
            driver = "org.mariadb.jdbc.Driver";
        }
        try {
            Class.forName(driver);
        } catch (ClassNotFoundException e) {
            throw new IllegalStateException("JDBC 驱动不在 classpath：" + driver, e);
        }
        String url = props.getProperty("url");
        // 目录表在资源库：把 URL 里的库名换成 resource。
        url = url.replaceFirst("(jdbc:mysql://[^/]+/)[^?]*", "$1resource");
        if (url.startsWith("jdbc:mysql:") && !url.contains("permitMysqlScheme")) {
            url = url + (url.contains("?") ? "&" : "?") + "permitMysqlScheme=true";
        }
        loader = new ResourceZoneLoader(
                new DriverManagerDataSource(url, props.getProperty("user"), props.getProperty("password")));
    }

    @Test
    void readsTheRealDirectory() {
        LoadedZones snapshot = loader.loadSnapshot(System.currentTimeMillis());
        List<LoginProperties.Zone> zones = snapshot.zones();

        assertFalse(zones.isEmpty(), "真实资源库的 zoneconfig 不应为空（为空说明连错库或表被清空）");
        for (LoginProperties.Zone zone : zones) {
            assertTrue(zone.zoneId() > 0, "zoneId 必须为正：" + zone);
            assertNotNull(zone.name(), "区服名不能为 null：" + zone);
            // 地址可以缺失（节点未登记），但缺少地址的服必须不可登录。
            if (zone.hostPort() == null || zone.hostPort().isBlank()) {
                assertFalse(zone.open(), "没有地址的区服不能是可登录状态：" + zone);
            } else {
                assertTrue(zone.hostPort().contains(":"), "地址必须是 host:port：" + zone);
            }
            if (zone.open()) {
                assertTrue(zone.peer() != null && zone.peer().contains(":"),
                        "可登录区服必须配置 nodeconfig.PeerHostPort：" + zone);
            }
        }
        for (ZoneRoute route : snapshot.routes().values()) {
            assertTrue(route.zoneUnitId() > 0, "路由目标单元必须为正：" + route);
            assertFalse(route.peerMissing(), "资源库路由缺 PeerHostPort：" + route);
            assertTrue(route.peer().contains(":"), "peer 必须是 host:port：" + route);
        }
        // 目录不变量（zoneId 唯一、合服单元自洽）已由 ZoneDirectorySnapshot 在 load 内部校验，
        // 能走到这里说明它们成立。
    }

    @Test
    void configuredMergeRouteCanBeVerifiedAgainstRealSchema() {
        String oldZone = System.getProperty("login.it.old-zone-id");
        String expectedUnit = System.getProperty("login.it.expected-unit-id");
        String expectedPeer = System.getProperty("login.it.expected-peer");
        Assumptions.assumeTrue(oldZone != null && expectedUnit != null && expectedPeer != null,
                "未提供 login.it.old-zone-id/expected-unit-id/expected-peer，跳过指定合服路由断言");

        ZoneRoute route = loader.loadSnapshot(System.currentTimeMillis())
                .route(Integer.parseInt(oldZone))
                .orElseThrow(() -> new AssertionError("合服老区没有路由：" + oldZone));
        assertEquals(Integer.parseInt(expectedUnit), route.zoneUnitId());
        assertEquals(expectedPeer, route.peer());
    }

    @Test
    void cachedDirectoryServesTheSameContent() {
        ResourceZoneDirectory directory = ResourceZoneDirectory.of(loader, java.time.Clock.systemUTC(), 60_000L);

        List<LoginProperties.Zone> all = directory.all();
        assertFalse(all.isEmpty());
        for (LoginProperties.Zone zone : all) {
            Optional<LoginProperties.Zone> found = directory.find(zone.zoneId());
            assertTrue(found.isPresent());
            assertTrue(found.get().open() == zone.open());
        }
    }
}
