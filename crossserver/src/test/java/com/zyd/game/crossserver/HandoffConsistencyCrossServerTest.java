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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import javax.sql.DataSource;

import org.junit.After;
import org.junit.BeforeClass;
import org.junit.Test;

import com.zyd.game.misc.warzone.placement.ShardKey;
import com.zyd.game.rpc.core.RpcServer;
import com.zyd.game.rpc.crossserver.CrossServerClient;
import com.zyd.game.rpc.warzone.PlacementControlClient;
import com.zyd.game.rpc.warzone.WarZoneQueryClient;
import com.zyd.game.rpc.warzone.store.JdbcCrossNodeStore;
import com.zyd.game.rpc.warzone.store.JdbcShardLeaseStore;

/**
 * <b>交接期间的数据一致性与隔离</b>（P1 的判据）。两个真进程 + 真库 + 真控制面。
 *
 * <h2>它钉住三条「切主必须成立的」性质</h2>
 * <ol>
 *   <li><b>同机其它组零影响</b>：A 同时持有两组时切走其中一组，另一组在整个窗口内必须一直能服务。
 *       旧实现（一组交接 → 整版本 {@code DRAINING} → {@code UNLOADED}）会让它集体停服且不可自恢复。</li>
 *   <li><b>在跑的写不丢</b>：发一个耗时 2.5 秒的写请求，随即触发切主（续租 2 秒后到达）。
 *       旧实现在 2 秒时就刷库 —— 那条写还没算进状态里，新主接管后它永久丢失。
 *       新实现先 fence 再在组级 Actor 上排屏障，刷库必然发生在它之后。</li>
 *   <li><b>刷库失败不上报 FLUSHED</b>：那一组停在 MIGRATING 且已停接客（数据一致但暂不可用），
 *       由后续续租重试或人工强切处理，而不是「假装成功」。</li>
 * </ol>
 *
 * <p><b>怎么判「丢没丢写」</b>：子进程的玩法把「已处理条数」在刷库时追加写到文件。
 * 用例只断言守恒关系：{@code 刷库看到的条数 >= 已应答的条数}（应答发生在 handle 返回之后，
 * 所以刷库若早于那一步就会小于）。
 *
 * <p>缺省跳过：见 {@link CrossServerDbTestSupport#open()}。
 */
public class HandoffConsistencyCrossServerTest {

    private static final long READY_TIMEOUT_MS = 60_000L;

    private static final long HANDOFF_TIMEOUT_MS = 90_000L;

    /** 慢操作时长：必须大于「续租间隔 2 秒」，才能保证交接到达时它还在跑。 */
    private static final long SLOW_MS = 2_500L;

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
    public void switchingOneGroupShouldNotAffectItsSiblingAndShouldNotLoseInFlightWrites() throws Exception {
        String purpose = CrossServerDbTestSupport.newPurpose();
        purposes.add(purpose);
        String firstNode = CrossServerDbTestSupport.newNodeId("cross-a");
        String secondNode = CrossServerDbTestSupport.newNodeId("cross-b");
        nodeIds.add(firstNode);
        nodeIds.add(secondNode);
        int firstPort = CrossServerDbTestSupport.freePort();
        int secondPort = CrossServerDbTestSupport.freePort();

        JdbcCrossNodeStore nodes = new JdbcCrossNodeStore(dataSource);
        // 每台最多 2 组 → CONTIGUOUS_PACK 会把两组装到同一台（这正是要验证的场景）。
        CrossServerDbTestSupport.Scenario scenario = CrossServerDbTestSupport.prepare(dataSource, nodes, purpose,
                new CrossServerDbTestSupport.NodeSpec(firstNode, "127.0.0.1", firstPort),
                new CrossServerDbTestSupport.NodeSpec(secondNode, "127.0.0.1", secondPort), 2);
        String ownerNode = scenario.placement().placements().get(0).ownerNodeId();
        assertTrue("本用例要求两组都在同一台（否则验证不了「切一组不连坐」），实际方案："
                        + scenario.placement().placements(),
                scenario.placement().placements().stream()
                        .allMatch(group -> group.ownerNodeId().equals(ownerNode)));
        String spareNode = ownerNode.equals(firstNode) ? secondNode : firstNode;
        int ownerPort = ownerNode.equals(firstNode) ? firstPort : secondPort;
        int sparePort = ownerNode.equals(firstNode) ? secondPort : firstPort;
        List<Integer> ownerGroups = scenario.groupsOwnedBy(ownerNode);
        int movedGroup = ownerGroups.get(0);
        int siblingGroup = ownerGroups.get(1);

        controlPlane = CrossServerDbTestSupport.controlPlane(dataSource);
        int controlPort = controlPlane.port();
        Path stateFile = Path.of("target", "handoff-consistency", ownerNode + ".state");
        Files.createDirectories(stateFile.getParent());

        Started owner = startHost(ownerNode, purpose, ownerPort, controlPort, stateFile);
        Started spare = startHost(spareNode, purpose, sparePort, controlPort, null);
        children.add(owner.process());
        children.add(spare.process());
        assertEquals("持有者应当装 2 组（其实装了 " + owner.shards() + " 组）\n" + owner.process().allOutput(),
                2, owner.shards());
        assertEquals("备用机此时应当装 0 组", 0, spare.shards());

        JdbcShardLeaseStore leases = new JdbcShardLeaseStore(dataSource);
        long epochBefore = leases.leasesOf(ownerNode).stream()
                .filter(lease -> lease.groupIndex() == movedGroup).findFirst().orElseThrow().ownerEpoch();

        CrossServerClient toOwner = CrossServerClient.connect("127.0.0.1", ownerPort, 10_000L);
        CrossServerClient toSpare = CrossServerClient.connect("127.0.0.1", sparePort, 10_000L);
        PlacementControlClient control = CrossServerDbTestSupport.control("127.0.0.1", controlPort);
        try {
            // 前置：两组都在服务。
            assertTrue(toOwner.call(purpose, scenario.snapshotVersion(), siblingGroup,
                    scenario.memberZoneOf(siblingGroup), "e2e.ping", new byte[]{5}).ok());

            // 1) 发起一条"慢写"（2.5s），它会在交接到达（约 2s）时仍在执行。
            AtomicInteger acked = new AtomicInteger();
            AtomicBoolean stopped = new AtomicBoolean();
            Thread slow = new Thread(() -> {
                try {
                    CrossServerClient.Reply reply = toOwner.call(purpose, scenario.snapshotVersion(), movedGroup,
                            scenario.memberZoneOf(movedGroup), "e2e.slow", new byte[0]);
                    if (reply.ok()) {
                        acked.incrementAndGet();
                    }
                } catch (RuntimeException e) {
                    // 慢写没拿到结论：这里不计数，用例会从"守恒关系"上看出来
                }
            }, "slow-write");
            slow.start();

            // 2) 只要慢写在跑，就立刻请求切主（续租 2s 后会到达，此时慢写还没结束）。
            Thread.sleep(300L);
            PlacementControlClient.SwitchoverResult accepted = control.switchover(
                    new ShardKey(purpose, scenario.snapshotVersion(), movedGroup), epochBefore, spareNode,
                    "e2e", "交接一致性演练", false);
            assertTrue("切主请求必须被接受：" + accepted.message(), accepted.accepted());

            // 3) 交接窗口内持续打「同机另一组」：一次失败都不允许（旧实现这里会集体 MIGRATING）。
            AtomicInteger siblingFailures = new AtomicInteger();
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(HANDOFF_TIMEOUT_MS);
            while (System.nanoTime() < deadline) {
                CrossServerClient.Reply sibling = toOwner.call(purpose, scenario.snapshotVersion(), siblingGroup,
                        scenario.memberZoneOf(siblingGroup), "e2e.ping", new byte[]{5});
                if (!sibling.ok()) {
                    siblingFailures.incrementAndGet();
                }
                boolean handedOff = leases.leasesOf(spareNode).stream()
                        .anyMatch(lease -> lease.groupIndex() == movedGroup && lease.ownerEpoch() > epochBefore);
                if (handedOff) {
                    stopped.set(true);
                    break;
                }
                Thread.sleep(200L);
            }
            slow.join(TimeUnit.SECONDS.toMillis(30));

            assertTrue("等不到交接完成（备用机应当拿到第 " + movedGroup + " 组，epoch 应 > " + epochBefore + "）"
                    + "\n持有者输出：\n" + owner.process().allOutput()
                    + "\n备用机输出：\n" + spare.process().allOutput(), stopped.get());
            assertEquals("切一组不该让同机另一组失败任何一次（旧实现会整版本 DRAINING）", 0,
                    siblingFailures.get());

            // 4) 守恒：刷库看到的条数必须 >= 已应答条数 —— 少一个就说明有写在刷库之后才落地（丢了）。
            assertEquals("这条慢写本身应当成功（它是在 fence 之前被受理的）", 1, acked.get());
            long flushed = lastFlushedCount(stateFile);
            assertTrue("交接刷库必须包含在跑的写：flushed=" + flushed + "，acked=" + acked.get()
                            + "\n持有者输出：\n" + owner.process().allOutput(),
                    flushed >= acked.get());

            // 5) 交接完成后，备用机开始服务这一组；原持有者仍活着（只是不再服务它）。
            await("备用机装载第 " + movedGroup + " 组", HANDOFF_TIMEOUT_MS,
                    () -> spare.process().outputContains(TestFeatureModule.LOADED_PREFIX + movedGroup));
            assertTrue("交接完成后备用机必须能服务这一组",
                    toSpare.call(purpose, scenario.snapshotVersion(), movedGroup,
                            scenario.memberZoneOf(movedGroup), "e2e.ping", new byte[]{7}).ok());
            assertTrue("原持有者应当还在服务另一组",
                    toOwner.call(purpose, scenario.snapshotVersion(), siblingGroup,
                            scenario.memberZoneOf(siblingGroup), "e2e.ping", new byte[]{5}).ok());
        } finally {
            toOwner.close();
            toSpare.close();
            control.close();
        }
    }

    // ------------------------------------------------------------------ 工具

    /** 读状态文件里最后一次 {@code flushed=N}；没有就返回 -1（说明根本没刷库）。 */
    private static long lastFlushedCount(Path stateFile) {
        if (!Files.isRegularFile(stateFile)) {
            return -1L;
        }
        long last = -1L;
        try {
            for (String line : Files.readAllLines(stateFile, StandardCharsets.UTF_8)) {
                if (line.startsWith("flushed=")) {
                    last = Long.parseLong(line.substring("flushed=".length()).trim());
                }
            }
        } catch (java.io.IOException e) {
            throw new IllegalStateException("读不了交接状态文件：" + stateFile, e);
        }
        return last;
    }

    /** 起好的子进程 + 它 READY 行里解析出的端口与分片数。 */
    record Started(ChildProcess process, int port, int shards) {
    }

    private Started startHost(String nodeId, String purpose, int port, int controlPort, Path stateFile)
            throws Exception {
        Path dir = Path.of("target", "handoff-consistency", nodeId);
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
        List<String> extra = new java.util.ArrayList<>();
        extra.add("-D" + TestFeatureModule.SLOW_MS_PROPERTY + "=" + SLOW_MS);
        if (stateFile != null) {
            extra.add("-D" + TestFeatureModule.STATE_FILE_PROPERTY + "=" + stateFile.toAbsolutePath());
        }
        Path argFile = ChildProcess.writeArgFileWithExtra(dir.resolve("child.args"), purpose, extra,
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
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (System.nanoTime() < deadline) {
            if (condition.met()) {
                return;
            }
            Thread.sleep(200L);
        }
        throw new AssertionError("等 " + timeoutMs + "ms 仍不满足：" + what);
    }
}
