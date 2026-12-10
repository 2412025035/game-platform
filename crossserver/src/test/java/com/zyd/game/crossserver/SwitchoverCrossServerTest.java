package com.zyd.game.crossserver;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import javax.sql.DataSource;

import org.junit.After;
import org.junit.BeforeClass;
import org.junit.Test;

import com.zyd.game.misc.warzone.placement.ShardKey;
import com.zyd.game.rpc.core.RpcServer;
import com.zyd.game.rpc.crossserver.CrossServerClient;
import com.zyd.game.rpc.warzone.PlacementControlClient;
import com.zyd.game.rpc.warzone.PlacementQueryClient;
import com.zyd.game.rpc.warzone.store.JdbcCrossNodeStore;
import com.zyd.game.rpc.warzone.store.JdbcShardLeaseStore;

/**
 * <b>交接（手工切主）端到端</b>：两个真进程 + 真库 + 真控制面，验证设计 §5 的 HA 承诺：
 * 「原主停接客 → 排空 → 刷库 → 上报 → 代次 +1 → 新主接手」。
 *
 * <h2>为什么这条必须单独做</h2>
 * 交接是这套架构里**唯一会同时动两个进程状态**的动作：原主必须自己停下来（不是被踢），
 * 新主必须自己发现「又派了组给我」。两件事都只在真进程里发生 —— 单进程用例覆盖不到
 * 「A 停了而 B 起来了」这个时间差，而那正是双写窗口所在。
 *
 * <h2>它断言的三段（按发生顺序）</h2>
 * <ol>
 *   <li>切主请求被接受，租约先进入 {@code MIGRATING}（此时写还没转手）；</li>
 *   <li>原主下一次续租收到 {@code DRAIN} → 停接客（跨服调用变 {@code NOT_OWNER}）→
 *       刷库 → 上报 {@code FLUSHED} → 租约换成新主且<b>代次 +1</b>；</li>
 *   <li>新主在下一次「拿指派」时发现这一组 → 装载单元 → 开始服务。</li>
 * </ol>
 * 第 3 段最长要等 30 秒（{@code CrossShardCoordinator.ASSIGNMENTS_REFRESH_MS}）：
 * 续租只回答「这些组还归不归我」，发现新组必须问 {@code assignmentsOf}，
 * 所以这里用 90 秒的轮询上限而不是调短常量 —— 那个常量是生产取值，不该为了用例改。
 *
 * <p>缺省跳过：见 {@link CrossServerDbTestSupport#open()}。
 */
public class SwitchoverCrossServerTest {

    private static final long READY_TIMEOUT_MS = 60_000L;

    /** 交接完成的上限：包含原主下一次续租（2s）+ 新主下一次拿指派（最坏 30s）+ 装载。 */
    private static final long HANDOFF_TIMEOUT_MS = 90_000L;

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
    public void gracefulSwitchoverShouldMoveTheGroupAndBumpTheEpoch() throws Exception {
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
        int movedGroup = scenario.groupOwnedBy(nodeA);
        int otherGroup = scenario.groupOwnedBy(nodeB);

        controlPlane = CrossServerDbTestSupport.controlPlane(dataSource);
        int controlPort = controlPlane.port();
        Started childA = startHost(nodeA, purpose, portA, controlPort);
        Started childB = startHost(nodeB, purpose, portB, controlPort);
        children.add(childA.process());
        children.add(childB.process());
        assertEquals("A 应当装 1 组", 1, childA.shards());
        assertEquals("B 应当装 1 组", 1, childB.shards());

        ShardKey key = new ShardKey(purpose, scenario.snapshotVersion(), movedGroup);
        JdbcShardLeaseStore leases = new JdbcShardLeaseStore(dataSource);
        long epochBefore = leaseOf(leases, nodeA, key).ownerEpoch();

        CrossServerClient clientToA = CrossServerClient.connect("127.0.0.1", portA, 5_000L);
        CrossServerClient clientToB = CrossServerClient.connect("127.0.0.1", portB, 5_000L);
        PlacementControlClient control = CrossServerDbTestSupport.control("127.0.0.1", controlPort);
        PlacementQueryClient query = CrossServerDbTestSupport.query("127.0.0.1", controlPort);
        try {
            // 前置：A 正在服务这一组。
            assertTrue("切主前 A 必须能服务第 " + movedGroup + " 组",
                    clientToA.call(purpose, scenario.snapshotVersion(), movedGroup,
                            scenario.memberZoneOf(movedGroup), "e2e.ping", new byte[]{1}).ok());

            // 1) 请求切主（优雅，非强切）：先只进 MIGRATING。
            PlacementControlClient.SwitchoverResult accepted = control.switchover(key, epochBefore, nodeB,
                    "e2e", "演练手工切主", false);
            assertTrue("切主请求必须被接受，实际：" + accepted.message(), accepted.accepted());
            assertEquals("优雅切主这一步只应置 MIGRATING（写还没转手）", "MIGRATING", accepted.state());
            assertEquals("代次在交接完成前不推进", epochBefore, accepted.ownerEpoch());

            // 2) 原主被要求排空后立刻停接客：跨服调用必须被拒。
            await("原主停止服务第 " + movedGroup + " 组", HANDOFF_TIMEOUT_MS, () -> !clientToA.call(purpose,
                    scenario.snapshotVersion(), movedGroup, scenario.memberZoneOf(movedGroup), "e2e.ping",
                    new byte[0]).ok());
            ContextAware.assertNotOwner(clientToA, purpose, scenario.snapshotVersion(), movedGroup,
                    scenario.memberZoneOf(movedGroup));

            // 3) 交接完成：租约归 B、代次 +1、原主那把不再有效。
            await("租约交给 B 且代次 +1", HANDOFF_TIMEOUT_MS, () -> {
                List<com.zyd.game.misc.warzone.placement.ShardLease> ofB = leases.leasesOf(nodeB).stream()
                        .filter(lease -> lease.groupIndex() == movedGroup).toList();
                return ofB.size() == 1 && ofB.get(0).ownerEpoch() > epochBefore
                        && ofB.get(0).state() == com.zyd.game.misc.warzone.placement.LeaseState.ACTIVE;
            });
            assertTrue("原主不该再持有这一组",
                    leases.leasesOf(nodeA).stream().noneMatch(lease -> lease.groupIndex() == movedGroup));
            assertTrue("控制面视角：B 现在持有这一组",
                    query.activeShards(nodeB).stream().anyMatch(lease -> lease.groupIndex() == movedGroup));

            // 4) 新主装载完成并开始服务。
            await("B 装载第 " + movedGroup + " 组", HANDOFF_TIMEOUT_MS,
                    () -> childB.process().outputContains(TestFeatureModule.LOADED_PREFIX + movedGroup));
            CrossServerClient.Reply servedByB = clientToB.call(purpose, scenario.snapshotVersion(), movedGroup,
                    scenario.memberZoneOf(movedGroup), "e2e.ping", new byte[]{9});
            assertTrue("交接完成后 B 必须能服务这一组，实际：" + servedByB.status() + " / "
                    + servedByB.message() + "\nB 输出：\n" + childB.process().allOutput(), servedByB.ok());
            assertEquals(9, servedByB.payload()[0]);

            // 5) 另一组不受影响（交接只动被点名的那一组）。
            CrossServerClient.Reply untouched = clientToB.call(purpose, scenario.snapshotVersion(), otherGroup,
                    scenario.memberZoneOf(otherGroup), "e2e.ping", new byte[]{8});
            assertTrue("别的组不该被牵连，实际：" + untouched.status() + " / " + untouched.message(),
                    untouched.ok());

            assertFalse("原主进程必须还活着（只是不再服务那一组）",
                    childA.process().outputContains("[CrossServerHost] STOPPED "));
        } finally {
            clientToA.close();
            clientToB.close();
            control.close();
            query.close();
        }
    }

    // ------------------------------------------------------------------ 工具

    private static com.zyd.game.misc.warzone.placement.ShardLease leaseOf(JdbcShardLeaseStore leases,
                                                                         String nodeId, ShardKey key) {
        return leases.leasesOf(nodeId).stream()
                .filter(lease -> lease.groupIndex() == key.groupIndex())
                .findFirst()
                .orElseThrow(() -> new AssertionError(nodeId + " 上找不到第 " + key.groupIndex() + " 组的租约"));
    }

    /** 起好的子进程 + 它 READY 行里解析出的端口与分片数。 */
    record Started(ChildProcess process, int port, int shards) {
    }

    private Started startHost(String nodeId, String purpose, int port, int controlPort) throws Exception {
        Path dir = Path.of("target", "switchover", nodeId);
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
                        "--seconds=180"));
        ChildProcess child = ChildProcess.start(argFile, ChildProcess.CROSS_SERVER_READY, READY_TIMEOUT_MS);
        String ready = child.awaitLine(ChildProcess.CROSS_SERVER_READY, 1_000L);
        return new Started(child, child.intField(ready, "listenPort="), child.intField(ready, "shards="));
    }

    private interface Condition {
        boolean met() throws Exception;
    }

    private static void await(String what, long timeoutMs, Condition condition) throws Exception {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (System.nanoTime() < deadline) {
            if (condition.met()) {
                return;
            }
            Thread.sleep(200L);
        }
        throw new AssertionError("等 " + timeoutMs + "ms 仍不满足：" + what);
    }

    /** 把「拒绝码必须是 NOT_OWNER（客户端映射成 NO_ROUTE）」这条断言收在一处。 */
    private static final class ContextAware {

        private ContextAware() {
        }

        static void assertNotOwner(CrossServerClient client, String purpose, long snapshotVersion, int groupIndex,
                                   int zoneId) {
            CrossServerClient.Reply reply = client.call(purpose, snapshotVersion, groupIndex, zoneId, "e2e.ping",
                    new byte[0]);
            assertEquals("原主必须给 NOT_OWNER（映射成 NO_ROUTE），实际：" + reply.status() + " / "
                    + reply.message(), CrossServerClient.Status.NO_ROUTE, reply.status());
        }
    }
}
