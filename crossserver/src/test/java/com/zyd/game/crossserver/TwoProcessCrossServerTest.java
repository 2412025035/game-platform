package com.zyd.game.crossserver;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import javax.sql.DataSource;

import org.junit.After;
import org.junit.BeforeClass;
import org.junit.Test;

import com.zyd.game.rpc.core.RpcServer;
import com.zyd.game.rpc.crossserver.CrossServerClient;
import com.zyd.game.rpc.warzone.store.JdbcCrossNodeStore;

/**
 * <b>多进程端到端</b>：真的起两个跨服子进程（`CrossServerBootstrap`），验证「一台机器上多个进程」
 * 与「多台机器各一个进程」两种部署形态。
 *
 * <h2>为什么必须起真进程</h2>
 * {@code ActorManager} 是进程级单例、模块名就是 purpose，同一个 JVM 里起不了两台同 purpose 的宿主
 * （第二台关闭时撞「actor module not registered」）。而「两台各扛一半组」正是这套架构的核心行为，
 * 只能靠真进程验证。这条用例同时覆盖了子进程才走得到的三段：配置文件解析、{@code ServiceLoader}
 * 找到玩法模块、{@code READY} 协议行报出真实端口。
 *
 * <h2>两种形态分别证明什么</h2>
 * <ul>
 *   <li><b>一台机器多个进程</b>：两个子进程都注册在 {@code 127.0.0.1}、端口不同。
 *       证明「同机多开」不是靠进程内共享状态工作的（地址唯一、租约唯一）。</li>
 *   <li><b>多台机器各一个进程</b>：用两个<b>不同的回环地址</b>（{@code 127.0.0.1} / {@code 127.0.0.2}）
 *       模拟两台机器，并且调用方<b>只从节点目录取地址</b>，不假设 127.0.0.1。
 *       证明「换机器只改地址，不改代码」这条契约 —— 这正是真跨机部署唯一会踩的地方。</li>
 * </ul>
 *
 * <h2>它的局限（如实说明）</h2>
 * 本机只有一个物理机器，所以「多台机器」是用不同 IP 模拟的：两个子进程都能被两个地址访问到。
 * 真正要验证的「跨机」部分（地址由目录给出、调用方不假设本机）是覆盖到的；
 * 网络分区 / 跨机时钟差 / 防火墙这些属于部署环境，不在本用例范围。
 *
 * <h2>缺省跳过</h2>
 * 需要 {@code -Dwarzone.db.properties}（见 {@link CrossServerDbTestSupport#open()}），
 * 否则整类跳过。
 */
public class TwoProcessCrossServerTest {

    /** 等子进程打出 READY 的上限：包含 JVM 启动、连控制面、拉租约、装载单元。 */
    private static final long READY_TIMEOUT_MS = 60_000L;

    private static DataSource dataSource;

    private final List<String> purposes = new CopyOnWriteArrayList<>();

    private final List<String> nodeIds = new CopyOnWriteArrayList<>();

    private final List<ChildProcess> children = new CopyOnWriteArrayList<>();

    private RpcServer controlPlane;

    @BeforeClass
    public static void openDatabase() throws SQLException {
        dataSource = CrossServerDbTestSupport.open();
    }

    @After
    public void cleanUp() throws SQLException {
        for (ChildProcess child : children) {
            child.close();
        }
        if (controlPlane != null) {
            controlPlane.close();
        }
        CrossServerDbTestSupport.cleanUp(dataSource, purposes, nodeIds);
        children.clear();
        purposes.clear();
        nodeIds.clear();
    }

    @Test
    public void twoProcessesOnOneMachineShouldEachOwnHalfTheGroups() throws Exception {
        runTwoProcessScenario("127.0.0.1", "127.0.0.1", "同机两进程");
    }

    @Test
    public void twoProcessesOnDifferentAddressesShouldEachOwnHalfTheGroups() throws Exception {
        // 不同的回环地址 = 模拟「两台机器」：调用方只能按节点目录里的地址找过去。
        runTwoProcessScenario("127.0.0.1", "127.0.0.2", "不同地址（模拟两台机器）");
    }

    /**
     * 两个子进程各自装载自己那一半，并且跨进程调用落在正确的持有者上。
     *
     * @param hostA 节点 A 注册的地址
     * @param hostB 节点 B 注册的地址
     */
    private void runTwoProcessScenario(String hostA, String hostB, String what) throws Exception {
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
                new CrossServerDbTestSupport.NodeSpec(nodeA, hostA, portA),
                new CrossServerDbTestSupport.NodeSpec(nodeB, hostB, portB));
        assertEquals(what + "：两组必须落到两台不同机器", 2,
                scenario.placement().placements().stream()
                        .map(group -> group.ownerNodeId()).distinct().count());

        controlPlane = CrossServerDbTestSupport.controlPlane(dataSource);
        String controlHost = "127.0.0.1";
        int controlPort = controlPlane.port();

        // 起两个真进程（各自的 config），等各自 READY。
        Started childA = startChild(nodeA, purpose, hostA, portA, controlHost, controlPort);
        Started childB = startChild(nodeB, purpose, hostB, portB, controlHost, controlPort);
        children.add(childA.process());
        children.add(childB.process());

        assertEquals(what + "：A 应当只装 1 组（其实装了 " + childA.shards() + " 组）\n"
                + childA.process().allOutput(), 1, childA.shards());
        assertEquals(what + "：B 应当只装 1 组（其实装了 " + childB.shards() + " 组）\n"
                + childB.process().allOutput(), 1, childB.shards());
        assertEquals(what + "：READY 行报的端口必须就是配置里那个", portA, childA.port());
        assertEquals(what + "：READY 行报的端口必须就是配置里那个", portB, childB.port());

        int ownerGroup = scenario.groupOwnedBy(nodeA);
        int foreignGroup = scenario.groupOwnedBy(nodeB);

        // A 只装了自己那一组，B 同理（从子进程的输出里读）。
        assertTrue(what + "：A 装错组了\n" + childA.process().allOutput(),
                childA.process().outputContains(TestFeatureModule.LOADED_PREFIX + ownerGroup));
        assertTrue(what + "：A 不该装第 " + foreignGroup + " 组\n" + childA.process().allOutput(),
                !childA.process().outputContains(TestFeatureModule.LOADED_PREFIX + foreignGroup));
        assertTrue(what + "：B 装错组了\n" + childB.process().allOutput(),
                childB.process().outputContains(TestFeatureModule.LOADED_PREFIX + foreignGroup));

        // 跨进程调用：按节点自己注册的地址找过去（不假设 127.0.0.1）。
        CrossServerClient clientToA = CrossServerClient.connect(hostA, portA, 5_000L);
        CrossServerClient clientToB = CrossServerClient.connect(hostB, portB, 5_000L);
        try {
            CrossServerClient.Reply okA = clientToA.call(purpose, scenario.snapshotVersion(), ownerGroup,
                    scenario.memberZoneOf(ownerGroup), "e2e.ping", new byte[]{1});
            assertTrue(what + "：A 上的自有组必须能服务（" + hostA + ":" + portA + "），实际："
                    + okA.status() + " / " + okA.message(), okA.ok());
            assertEquals(1, okA.payload()[0]);

            CrossServerClient.Reply okB = clientToB.call(purpose, scenario.snapshotVersion(), foreignGroup,
                    scenario.memberZoneOf(foreignGroup), "e2e.ping", new byte[]{2});
            assertTrue(what + "：B 上的自有组必须能服务（" + hostB + ":" + portB + "），实际："
                    + okB.status() + " / " + okB.message(), okB.ok());
            assertEquals(2, okB.payload()[0]);

            CrossServerClient.Reply crossRejected = clientToA.call(purpose, scenario.snapshotVersion(),
                    foreignGroup, scenario.memberZoneOf(foreignGroup), "e2e.ping", new byte[0]);
            assertEquals(what + "：打到别人的进程必须回 NOT_OWNER（映射成 NO_ROUTE），实际："
                    + crossRejected.message(), CrossServerClient.Status.NO_ROUTE, crossRejected.status());
        } finally {
            clientToA.close();
            clientToB.close();
        }
    }

    // ------------------------------------------------------------------ 装配

    /** 起好的子进程 + 它 READY 行里解析出的端口与分片数。 */
    record Started(ChildProcess process, int port, int shards) {
    }

    private Started startChild(String nodeId, String purpose, String host, int port, String controlHost,
                               int controlPort) throws Exception {
        Path dir = Path.of("target", "two-process", nodeId);
        Files.createDirectories(dir);
        Path config = dir.resolve("crossserver.properties");
        // 租约 15s / 续租 2s：用例要在几十秒内看到「装载完成」，默认 5s 续租会让等待变长。
        Files.writeString(config, String.join("\n",
                "nodeId=" + nodeId,
                "purposes=" + purpose,
                "listenPort=" + port,
                "advertiseHost=" + host,
                "control.host=" + controlHost,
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
}
