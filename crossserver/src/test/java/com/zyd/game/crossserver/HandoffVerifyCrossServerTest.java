package com.zyd.game.crossserver;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import javax.sql.DataSource;

import org.junit.After;
import org.junit.BeforeClass;
import org.junit.Test;

import com.zyd.game.misc.warzone.placement.ShardKey;
import com.zyd.game.misc.warzone.placement.ShardLease;
import com.zyd.game.rpc.core.RpcServer;
import com.zyd.game.rpc.crossserver.CrossServerClient;
import com.zyd.game.rpc.warzone.PlacementControlClient;
import com.zyd.game.rpc.warzone.store.JdbcCrossNodeStore;
import com.zyd.game.rpc.warzone.store.JdbcShardLeaseStore;

/**
 * <b>交接对账（P3）的三条路径</b>：通过 / 不一致 / 旧主没给摘要。两个真进程 + 真库 + 真控制面。
 *
 * <h2>它钉住什么</h2>
 * <ol>
 *   <li><b>对账通过</b>：新主 {@code onLoad} 后拿到旧主的摘要，一致才注册单元并接客
 *       —— 用例读子进程打出的 {@code VERIFY} 协议行确认「摘要真的传到了新主」；</li>
 *   <li><b>对账不一致</b>：新主<b>不接客</b>（{@code NOT_OWNER}）、控制面把租约退回交接前的持有者
 *       且代次再 +1、旧主重新装载并恢复服务；日志里必须出现
 *       {@code crossserver.shard.verify.failed} 与 {@code crossserver.shard.reverted}；</li>
 *   <li><b>旧主没给摘要</b>：退化路径不能被挡住 —— 跳过对账、正常交接（{@code onVerifyHandoff} 不会被调用）。</li>
 * </ol>
 *
 * <p><b>「不一致」怎么造</b>：测试玩法 {@link TestFeatureModule} 的摘要模式
 * （{@code -Dcrossserver.test.digestMode=honest|liar|none}）。{@code liar} 让新主算出的摘要必然与旧主不同，
 * 于是对账结论必然是不通过 —— 被测的是框架在「不通过」时的动作，而不是业务怎么算摘要。
 *
 * <p>缺省跳过：见 {@link CrossServerDbTestSupport#open()}。
 */
public class HandoffVerifyCrossServerTest {

    private static final long READY_TIMEOUT_MS = 60_000L;

    /** 交接 + 回退 + 旧主重新装载（旧主每 {@code renewIntervalMs} 才发现自己被还回来）。 */
    private static final long HANDOFF_TIMEOUT_MS = 90_000L;

    /** 续租间隔：小一点让「切主 → 回退 → 重新装载」在几秒内跑完。 */
    private static final long RENEW_INTERVAL_MS = 1_000L;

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
    public void verificationShouldPassAndNewOwnerShouldServe() throws Exception {
        Fixture fixture = prepare("verify-ok", TestFeatureModule.DIGEST_MODE_HONEST,
                TestFeatureModule.DIGEST_MODE_HONEST);
        long epochBefore = fixture.epochOfOwner();
        CrossServerClient toOwner = CrossServerClient.connect("127.0.0.1", fixture.ownerPort(), 10_000L);
        CrossServerClient toTarget = CrossServerClient.connect("127.0.0.1", fixture.targetPort(), 10_000L);
        PlacementControlClient control = CrossServerDbTestSupport.control("127.0.0.1", fixture.controlPort());
        try {
            assertTrue("交接前原主应当能服务该组", fixture.serve(toOwner).ok());

            PlacementControlClient.SwitchoverResult accepted = control.switchover(
                    new ShardKey(fixture.purpose(), fixture.version(), fixture.movedGroup()), epochBefore,
                    fixture.targetNode(), "e2e", "对账通过演练", false);
            assertTrue("切主请求必须被接受：" + accepted.message(), accepted.accepted());

            await("新主装载并接客（对账通过）", HANDOFF_TIMEOUT_MS, () -> fixture.serve(toTarget).ok(),
                    outputs(fixture));
            // 1) 对账钩子确实被调用，且拿到的就是旧主摘要（honest 模式下两边都是 applied=0）。
            assertTrue("新主必须收到旧主摘要并完成对账，实际输出：\n" + fixture.target().allOutput(),
                    fixture.target().outputContains(TestFeatureModule.VERIFY_PREFIX + fixture.movedGroup()
                            + " expected=applied=0 actual=applied=0 ok=true"));
            // 2) 代次只 +1（对账通过不需要回退）。
            assertEquals(epochBefore + 1, fixture.epochOfTarget());
            // 3) 原主不再服务这一组（排空是异步的：先等它真的拒绝，再断言拒绝码）。
            await("原主排空并拒绝服务", HANDOFF_TIMEOUT_MS, () -> !fixture.serve(toOwner).ok(), outputs(fixture));
            CrossServerClient.Reply fromOwner = fixture.serve(toOwner);
            assertEquals("原主的拒绝必须是「不归我」（游戏服据此刷新路由；VERSION_MISMATCH 会让它一直打到本进程）",
                    CrossServerClient.Status.NO_ROUTE, fromOwner.status());
        } finally {
            toOwner.close();
            toTarget.close();
            control.close();
        }
    }

    @Test
    public void verificationFailureShouldRevertToPreviousOwnerAndRefuseService() throws Exception {
        Fixture fixture = prepare("verify-fail", TestFeatureModule.DIGEST_MODE_HONEST,
                TestFeatureModule.DIGEST_MODE_LIAR);
        long epochBefore = fixture.epochOfOwner();
        CrossServerClient toOwner = CrossServerClient.connect("127.0.0.1", fixture.ownerPort(), 10_000L);
        CrossServerClient toTarget = CrossServerClient.connect("127.0.0.1", fixture.targetPort(), 10_000L);
        PlacementControlClient control = CrossServerDbTestSupport.control("127.0.0.1", fixture.controlPort());
        try {
            assertTrue("交接前原主应当能服务该组", fixture.serve(toOwner).ok());

            PlacementControlClient.SwitchoverResult accepted = control.switchover(
                    new ShardKey(fixture.purpose(), fixture.version(), fixture.movedGroup()), epochBefore,
                    fixture.targetNode(), "e2e", "对账不一致演练", false);
            assertTrue("切主请求必须被接受：" + accepted.message(), accepted.accepted());

            // 1) 新主先跑完对账，结论必须是不通过（liar 模式：实际摘要必然比旧主多 1000）。
            await("新主跑完对账", HANDOFF_TIMEOUT_MS,
                    () -> fixture.target().outputContains(
                            TestFeatureModule.VERIFY_PREFIX + fixture.movedGroup()), outputs(fixture));
            assertTrue("对账结论必须是不通过，实际输出：\n" + fixture.target().allOutput(),
                    fixture.target().outputContains(TestFeatureModule.VERIFY_PREFIX + fixture.movedGroup()
                            + " expected=applied=0 actual=applied=1000 ok=false"));

            // 2) 新主不接客：带着未校验的数据接客就是数据事故。断言放在「对账已经跑完」之后，
            //    否则新主还没装载时返回 NOT_OWNER 是废话，钉不住任何东西。
            CrossServerClient.Reply fromTarget = fixture.serve(toTarget);
            assertFalse("对账不通过的新主绝不能服务该组", fromTarget.ok());
            assertEquals("新主的拒绝必须是「不归我」（游戏服据此刷新路由）",
                    CrossServerClient.Status.NO_ROUTE, fromTarget.status());

            // 3) 控制面把这一组退回交接前的持有者，代次再 +1（交接 +1，回退 +1）。
            await("租约退回原主且代次再 +1", HANDOFF_TIMEOUT_MS,
                    () -> fixture.epochOfOwner() >= epochBefore + 2, outputs(fixture));
            assertEquals("回退后代次必须是「交接 +1、回退 +1」", epochBefore + 2, fixture.epochOfOwner());
            assertEquals("回退后持有者必须是交接前的原主", fixture.ownerNode(),
                    fixture.leaseOfOwner().ownerNodeId());

            // 4) 新主必须留下「对账不一致」与「已回退」两条证据。
            assertTrue("新主必须打出对账失败事件，实际输出：\n" + fixture.target().allOutput(),
                    fixture.target().outputContains(CrossServerHost.EVENT_SHARD_VERIFY_FAILED));
            assertTrue("新主必须打出已回退事件，实际输出：\n" + fixture.target().allOutput(),
                    fixture.target().outputContains(CrossServerHost.EVENT_SHARD_REVERTED));

            // 4.1) 「不注册单元」这条契约从客户端看不出来：回退已经把租约拿走，router 的第一道门
            //      （归属校验）先回 NOT_OWNER，注册没注册都是同一个结论。只有日志能钉住它
            //      —— 对账不通过就绝不能走到「装载成功」那一行。
            assertFalse("对账不通过时不得打出装载成功事件（必须不注册单元），实际输出：\n"
                            + fixture.target().allOutput(),
                    fixture.target().outputContains(CrossServerHost.EVENT_SHARD_LOADED
                            + " purpose=" + fixture.purpose() + " snapshotVersion=" + fixture.version()
                            + " groupIndex=" + fixture.movedGroup()));

            // 5) 旧主重新装载并恢复服务（数据在它那边是已刷库且自洽的）。
            await("原主重新装载并恢复服务", HANDOFF_TIMEOUT_MS, () -> fixture.serve(toOwner).ok(),
                    outputs(fixture));
        } finally {
            toOwner.close();
            toTarget.close();
            control.close();
        }
    }

    @Test
    public void handoffShouldProceedWhenOldOwnerHasNoDigest() throws Exception {
        Fixture fixture = prepare("verify-none", TestFeatureModule.DIGEST_MODE_NONE,
                TestFeatureModule.DIGEST_MODE_HONEST);
        long epochBefore = fixture.epochOfOwner();
        CrossServerClient toOwner = CrossServerClient.connect("127.0.0.1", fixture.ownerPort(), 10_000L);
        CrossServerClient toTarget = CrossServerClient.connect("127.0.0.1", fixture.targetPort(), 10_000L);
        PlacementControlClient control = CrossServerDbTestSupport.control("127.0.0.1", fixture.controlPort());
        try {
            assertTrue("交接前原主应当能服务该组", fixture.serve(toOwner).ok());

            PlacementControlClient.SwitchoverResult accepted = control.switchover(
                    new ShardKey(fixture.purpose(), fixture.version(), fixture.movedGroup()), epochBefore,
                    fixture.targetNode(), "e2e", "旧主无摘要演练", false);
            assertTrue("切主请求必须被接受：" + accepted.message(), accepted.accepted());

            await("新主装载并接客（无摘要退化路径）", HANDOFF_TIMEOUT_MS, () -> fixture.serve(toTarget).ok(),
                    outputs(fixture));
            // 1) 没有摘要就不对账：钩子一次都不该被调用（否则等于凭空造出一个「必不一致」的结论）。
            assertFalse("旧主没给摘要时不得调用对账钩子，实际输出：\n" + fixture.target().allOutput(),
                    fixture.target().outputContains(TestFeatureModule.VERIFY_PREFIX));
            // 2) 退化路径照样正常交接：代次只 +1，没有回退。
            assertEquals(epochBefore + 1, fixture.epochOfTarget());
            // 3) 原主不再服务这一组（排空是异步的，要等）。
            await("原主排空并拒绝服务", HANDOFF_TIMEOUT_MS, () -> !fixture.serve(toOwner).ok(), outputs(fixture));
        } finally {
            toOwner.close();
            toTarget.close();
            control.close();
        }
    }

    // ------------------------------------------------------------------ 场景

    /**
     * 铺好场景（两组、两台各一组）+ 起控制面 + 起两台宿主。
     *
     * @param ownerDigestMode  原主（交接前持有者）的摘要模式
     * @param targetDigestMode 新主（交接目标）的摘要模式
     */
    private Fixture prepare(String name, String ownerDigestMode, String targetDigestMode) throws Exception {
        String purpose = CrossServerDbTestSupport.newPurpose();
        purposes.add(purpose);
        String firstNode = CrossServerDbTestSupport.newNodeId(name + "-a");
        String secondNode = CrossServerDbTestSupport.newNodeId(name + "-b");
        nodeIds.add(firstNode);
        nodeIds.add(secondNode);
        int firstPort = CrossServerDbTestSupport.freePort();
        int secondPort = CrossServerDbTestSupport.freePort();

        CrossServerDbTestSupport.Scenario scenario = CrossServerDbTestSupport.prepare(dataSource,
                new JdbcCrossNodeStore(dataSource), purpose,
                new CrossServerDbTestSupport.NodeSpec(firstNode, "127.0.0.1", firstPort),
                new CrossServerDbTestSupport.NodeSpec(secondNode, "127.0.0.1", secondPort));
        assertEquals("本用例要求两组分别落在两台（否则验证不了切主后的重新装载），实际方案："
                        + scenario.placement().placements(), 1,
                scenario.groupsOwnedBy(firstNode).size());
        assertEquals("本用例要求两组分别落在两台（否则验证不了切主后的重新装载），实际方案："
                        + scenario.placement().placements(), 1,
                scenario.groupsOwnedBy(secondNode).size());

        controlPlane = CrossServerDbTestSupport.controlPlane(dataSource);
        int controlPort = controlPlane.port();

        Started owner = startHost(name, firstNode, purpose, firstPort, controlPort, ownerDigestMode);
        Started target = startHost(name, secondNode, purpose, secondPort, controlPort, targetDigestMode);
        children.add(owner.process());
        children.add(target.process());
        assertEquals("原主应当装 1 组（其实装了 " + owner.shards() + " 组）\n" + owner.process().allOutput(),
                1, owner.shards());
        assertEquals("新主应当装 1 组（其实装了 " + target.shards() + " 组）\n" + target.process().allOutput(),
                1, target.shards());

        JdbcShardLeaseStore leases = new JdbcShardLeaseStore(dataSource);
        return new Fixture(purpose, scenario.snapshotVersion(), firstNode, secondNode,
                scenario.groupOwnedBy(firstNode), firstPort, secondPort, controlPort,
                scenario.memberZoneOf(scenario.groupOwnedBy(firstNode)), leases, owner.process(),
                target.process());
    }

    /** 一套起好的场景：原主 / 新主 / 要切的那一组 / 租约读取。 */
    private record Fixture(String purpose, long version, String ownerNode, String targetNode, int movedGroup,
                           int ownerPort, int targetPort, int controlPort, int memberZone,
                           JdbcShardLeaseStore leases, ChildProcess owner, ChildProcess target) {

        ShardLease leaseOfOwner() {
            return leaseOf(ownerNode);
        }

        ShardLease leaseOfTarget() {
            return leaseOf(targetNode);
        }

        long epochOfOwner() {
            ShardLease lease = leaseOfOwner();
            return lease == null ? -1L : lease.ownerEpoch();
        }

        long epochOfTarget() {
            ShardLease lease = leaseOf(targetNode);
            return lease == null ? -1L : lease.ownerEpoch();
        }

        /** 用「第 movedGroup 组里的一个成员服」发起一次调用（回显负载，只判结论）。 */
        CrossServerClient.Reply serve(CrossServerClient client) {
            return client.call(purpose, version, movedGroup, memberZone, "e2e.ping", new byte[]{5});
        }

        private ShardLease leaseOf(String nodeId) {
            return leases.leasesOf(nodeId).stream()
                    .filter(lease -> lease.groupIndex() == movedGroup)
                    .findFirst().orElse(null);
        }
    }

    /** 起好的子进程 + 它 READY 行里解析出的端口与分片数。 */
    private record Started(ChildProcess process, int port, int shards) {
    }

    private Started startHost(String name, String nodeId, String purpose, int port, int controlPort,
                              String digestMode) throws Exception {
        Path dir = Path.of("target", "handoff-verify", name, nodeId);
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
                "renewIntervalMs=" + RENEW_INTERVAL_MS,
                "fenceLeadMs=3000",
                ""), StandardCharsets.UTF_8);
        List<String> extra = new ArrayList<>();
        extra.add("-D" + TestFeatureModule.DIGEST_MODE_PROPERTY + "=" + digestMode);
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
        await(what, timeoutMs, condition, () -> "");
    }

    /** 超时失败时把上下文（通常是两台的子进程输出）拼进消息：否则现象只是「等不到」。 */
    private static void await(String what, long timeoutMs, Condition condition, Supplier<String> context)
            throws Exception {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (System.nanoTime() < deadline) {
            if (condition.met()) {
                return;
            }
            Thread.sleep(200L);
        }
        throw new AssertionError("等 " + timeoutMs + "ms 仍不满足：" + what + context.get());
    }

    /** 两台的输出 + 租约行 + 存活（失败消息用）。 */
    private static Supplier<String> outputs(Fixture fixture) {
        return () -> "\n租约（原主视角）：" + fixture.leaseOfOwner()
                + "\n租约（新主视角）：" + fixture.leaseOfTarget()
                + "\n存活：原主=" + fixture.owner().isAlive() + " 新主=" + fixture.target().isAlive()
                + "\n原主输出：\n" + fixture.owner().allOutput()
                + "\n新主输出：\n" + fixture.target().allOutput();
    }
}