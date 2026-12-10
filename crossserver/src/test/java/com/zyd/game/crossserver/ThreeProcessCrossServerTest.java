package com.zyd.game.crossserver;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CopyOnWriteArrayList;

import javax.sql.DataSource;

import org.junit.After;
import org.junit.BeforeClass;
import org.junit.Test;

import com.zyd.game.rpc.crossserver.CrossServerClient;
import com.zyd.game.rpc.warzone.store.JdbcCrossNodeStore;

/**
 * <b>三进程端到端</b>：控制面（`WarZonePublishProcess`）+ 两台跨服宿主，**全是独立 JVM**。
 *
 * <h2>它多证明了什么</h2>
 * {@link TwoProcessCrossServerTest} 的控制面还在测试 JVM 内（只是绑了真 gRPC 端口）。
 * 这条把控制面也换成真进程，于是覆盖了「跨服只依赖控制面的 gRPC 契约」这一条 ——
 * 控制面的 JDBC 配置、驱动、库连接全部由它自己的 properties 决定，跨服侧一行都不用改。
 * 这也是生产上的真实形态：控制面与跨服不在同一台机器上。
 *
 * <h2>为什么发布进程要启用 {@code placement}</h2>
 * 只有启用承载装配（{@code placement=true}）时，`WarZonePublishRole` 才会把
 * {@code PlacementQueryService} 与 {@code PlacementControlService} 一起挂到 gRPC 上；
 * 不启用时跨服连上去只能查到「战区快照」，拿不到租约。
 *
 * <h2>它不验什么</h2>
 * 发布进程的<b>周期发布</b>（从 {@code warzone_rule} 算下一期）不在本用例范围：这里直接往库里写
 * 一份快照，让 {@code tickIntervalMs} 拉得很长、避免周期发布插进来改数据。周期的行为由
 * `server-rpc` 的 `WarZonePublishProcessTest` / `PeriodicPublishDriver` 用例覆盖。
 *
 * <p>缺省跳过：见 {@link CrossServerDbTestSupport#open()}。
 */
public class ThreeProcessCrossServerTest {

    private static final long READY_TIMEOUT_MS = 60_000L;

    /** 发布进程的属性键（{@code PublishProcessConfig} 里部分键是包内可见，这里按文档写字面量）。 */
    private static final String KEY_PURPOSE = "purpose";

    private static final String KEY_ZONE = "zone";

    private static final String KEY_PERIOD_DAYS = "periodDays";

    private static final String KEY_TICK_INTERVAL_MS = "tickIntervalMs";

    private static final String KEY_GRPC_PORT = "grpcPort";

    private static final String KEY_PLACEMENT = "placement";

    private static final String KEY_LEASE_TTL_MS = "leaseTtlMs";

    private static final String KEY_FAILOVER_GRACE_MS = "failoverGraceMs";

    private static final String KEY_WATCHDOG_INTERVAL_MS = "watchdogIntervalMs";

    private static DataSource dataSource;

    private final List<String> purposes = new CopyOnWriteArrayList<>();

    private final List<String> nodeIds = new CopyOnWriteArrayList<>();

    private final List<ChildProcess> children = new CopyOnWriteArrayList<>();

    @BeforeClass
    public static void openDatabase() throws SQLException {
        dataSource = CrossServerDbTestSupport.open();
    }

    @After
    public void cleanUp() throws SQLException {
        for (ChildProcess child : children) {
            child.close();
        }
        CrossServerDbTestSupport.cleanUp(dataSource, purposes, nodeIds);
        children.clear();
        purposes.clear();
        nodeIds.clear();
    }

    @Test
    public void controlPlaneAsItsOwnProcessShouldStillServeBothHosts() throws Exception {
        String purpose = CrossServerDbTestSupport.newPurpose();
        purposes.add(purpose);
        String nodeA = CrossServerDbTestSupport.newNodeId("cross-a");
        String nodeB = CrossServerDbTestSupport.newNodeId("cross-b");
        nodeIds.add(nodeA);
        nodeIds.add(nodeB);
        int portA = CrossServerDbTestSupport.freePort();
        int portB = CrossServerDbTestSupport.freePort();

        JdbcCrossNodeStore nodes = new JdbcCrossNodeStore(dataSource);
        CrossServerDbTestSupport.Scenario scenario = CrossServerDbTestSupport.prepare(dataSource, nodes, purpose,
                new CrossServerDbTestSupport.NodeSpec(nodeA, "127.0.0.1", portA),
                new CrossServerDbTestSupport.NodeSpec(nodeB, "127.0.0.1", portB));
        assertEquals("两组必须落到两台不同机器", 2,
                scenario.placement().placements().stream()
                        .map(group -> group.ownerNodeId()).distinct().count());

        // 1) 控制面：真进程（它自己连库）。
        int controlPort = CrossServerDbTestSupport.freePort();
        ChildProcess control = startControlPlane(purpose, controlPort);
        children.add(control);

        // 2) 两台宿主指向那个进程。
        Started childA = startHost(nodeA, purpose, portA, controlPort);
        Started childB = startHost(nodeB, purpose, portB, controlPort);
        children.add(childA.process());
        children.add(childB.process());

        assertEquals("A 应当只装 1 组（其实装了 " + childA.shards() + " 组）\n" + childA.process().allOutput(),
                1, childA.shards());
        assertEquals("B 应当只装 1 组（其实装了 " + childB.shards() + " 组）\n" + childB.process().allOutput(),
                1, childB.shards());

        int ownerGroup = scenario.groupOwnedBy(nodeA);
        int foreignGroup = scenario.groupOwnedBy(nodeB);
        assertTrue("A 应当装第 " + ownerGroup + " 组\n" + childA.process().allOutput(),
                childA.process().outputContains(TestFeatureModule.LOADED_PREFIX + ownerGroup));
        assertTrue("B 应当装第 " + foreignGroup + " 组\n" + childB.process().allOutput(),
                childB.process().outputContains(TestFeatureModule.LOADED_PREFIX + foreignGroup));

        // 3) 跨进程调用：各打自己的组成功，打别人的组回 NOT_OWNER。
        CrossServerClient clientToA = CrossServerClient.connect("127.0.0.1", portA, 5_000L);
        CrossServerClient clientToB = CrossServerClient.connect("127.0.0.1", portB, 5_000L);
        try {
            CrossServerClient.Reply okA = clientToA.call(purpose, scenario.snapshotVersion(), ownerGroup,
                    scenario.memberZoneOf(ownerGroup), "e2e.ping", new byte[]{1});
            assertTrue("A 的自有组必须能服务，实际：" + okA.status() + " / " + okA.message(), okA.ok());

            CrossServerClient.Reply okB = clientToB.call(purpose, scenario.snapshotVersion(), foreignGroup,
                    scenario.memberZoneOf(foreignGroup), "e2e.ping", new byte[]{2});
            assertTrue("B 的自有组必须能服务，实际：" + okB.status() + " / " + okB.message(), okB.ok());

            CrossServerClient.Reply rejected = clientToA.call(purpose, scenario.snapshotVersion(), foreignGroup,
                    scenario.memberZoneOf(foreignGroup), "e2e.ping", new byte[0]);
            assertEquals("打到别人的进程必须回 NOT_OWNER（映射成 NO_ROUTE），实际：" + rejected.message(),
                    CrossServerClient.Status.NO_ROUTE, rejected.status());
        } finally {
            clientToA.close();
            clientToB.close();
        }
    }

    // ------------------------------------------------------------------ 装配

    /** 起好的子进程 + 它 READY 行里解析出的端口与分片数。 */
    record Started(ChildProcess process, int port, int shards) {
    }

    private ChildProcess startControlPlane(String purpose, int grpcPort) throws Exception {
        Path dir = Path.of("target", "three-process", "control");
        Files.createDirectories(dir);
        Properties database = databaseProperties();
        Path config = dir.resolve("publish.properties");
        StringBuilder text = new StringBuilder(512);
        text.append(KEY_PURPOSE).append('=').append(purpose).append('\n');
        text.append(KEY_ZONE).append("=UTC\n");
        text.append(KEY_PERIOD_DAYS).append("=7\n");
        // 周期发布的提前量（本用例不触发发布，但它们是必填键）。
        text.append("leadTimeMs=3600000\n");
        text.append("prepareByMs=600000\n");
        // 周期发布拉远：本用例只要「服务能力」，不要它顺手发布新版本改掉我准备的数据。
        text.append(KEY_TICK_INTERVAL_MS).append("=600000\n");
        text.append(KEY_GRPC_PORT).append('=').append(grpcPort).append('\n');
        text.append(KEY_PLACEMENT).append("=true\n");
        text.append(KEY_LEASE_TTL_MS).append("=15000\n");
        text.append(KEY_FAILOVER_GRACE_MS).append("=10000\n");
        text.append(KEY_WATCHDOG_INTERVAL_MS).append("=5000\n");
        text.append("url=").append(database.getProperty("url")).append('\n');
        text.append("user=").append(database.getProperty("user")).append('\n');
        text.append("password=").append(database.getProperty("password", "")).append('\n');
        text.append("driver=").append(database.getProperty("driver", "")).append('\n');
        // 目录源指向同一个库：本用例不触发周期发布，所以它不会被真正读取。
        text.append("directory.url=").append(database.getProperty("url")).append('\n');
        Files.writeString(config, text.toString(), StandardCharsets.UTF_8);

        Path argFile = ChildProcess.writeArgFile(dir.resolve("control.args"), null,
                com.zyd.game.rpc.warzone.publish.WarZonePublishProcess.class.getName(), List.of(
                        "--config=" + config.toAbsolutePath(),
                        "--seconds=120"));
        return ChildProcess.start(argFile, ChildProcess.CONTROL_PLANE_READY, READY_TIMEOUT_MS);
    }

    private Started startHost(String nodeId, String purpose, int port, int controlPort) throws Exception {
        Path dir = Path.of("target", "three-process", nodeId);
        Files.createDirectories(dir);
        Path config = dir.resolve("crossserver.properties");
        Files.writeString(config, String.join("\n",
                "nodeId=" + nodeId,
                "purposes=" + purpose,
                "listenPort=" + port,
                "advertiseHost=127.0.0.1",
                "control.host=127.0.0.1",
                "control.port=" + controlPort,
                "nodePools=default",
                "role=PRIMARY",
                "deadlineMs=5000",
                "leaseTtlMs=15000",
                "renewIntervalMs=2000",
                "fenceLeadMs=3000",
                ""), StandardCharsets.UTF_8);
        Path argFile = ChildProcess.writeArgFile(dir.resolve("child.args"), purpose,
                CrossServerBootstrap.class.getName(), List.of(
                        "--config=" + config.toAbsolutePath(),
                        "--seconds=120"));
        ChildProcess child = ChildProcess.start(argFile, ChildProcess.CROSS_SERVER_READY, READY_TIMEOUT_MS);
        String ready = child.awaitLine(ChildProcess.CROSS_SERVER_READY, 1_000L);
        return new Started(child, child.intField(ready, "listenPort="), child.intField(ready, "shards="));
    }

    /** 用例自己的库配置（与夹具同源；控制面要自己连库，所以得把三项抄进它的 properties）。 */
    private static Properties databaseProperties() throws Exception {
        String path = System.getProperty("warzone.db.properties");
        if (path == null || path.isBlank()) {
            path = System.getProperty("platform.db.properties");
        }
        Properties properties = new Properties();
        try (java.io.InputStream in = Files.newInputStream(Path.of(path))) {
            properties.load(in);
        }
        properties.setProperty("url", CrossServerDbTestSupport.withDatabase(
                properties.getProperty("url"), "platform_warzone"));
        return properties;
    }
}
