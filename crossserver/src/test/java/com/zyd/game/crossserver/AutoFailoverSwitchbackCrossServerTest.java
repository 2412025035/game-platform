package com.zyd.game.crossserver;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import javax.sql.DataSource;

import org.junit.After;
import org.junit.BeforeClass;
import org.junit.Test;

import com.zyd.game.misc.warzone.placement.CrossNodeInfo;
import com.zyd.game.misc.warzone.placement.CrossNodeRole;
import com.zyd.game.misc.warzone.placement.CrossNodeStatus;
import com.zyd.game.misc.warzone.placement.ShardKey;
import com.zyd.game.misc.warzone.placement.ShardLease;
import com.zyd.game.rpc.crossserver.CrossServerClient;
import com.zyd.game.rpc.warzone.PlacementControlClient;
import com.zyd.game.rpc.warzone.store.JdbcCrossNodeStore;
import com.zyd.game.rpc.warzone.store.JdbcShardLeaseStore;

/**
 * <b>节点故障自动接管 + 手工切回，零丢数串验</b>（P4 验收场景 2）。四台独立 JVM + 真库。
 *
 * <h2>它钉住的两段链路</h2>
 * <ol>
 *   <li><b>崩溃 → 自动接管</b>：主节点用 {@link ChildProcess#kill()} 强杀（
 *       {@code destroyForcibly()}，<b>没有关闭钩子</b>，租约来不及续、也来不及刷库）——
 *       这正是「机器断电」的形态。控制面 {@code LeaseWatchdog} 必须等租约过期 + 宽限期后
 *       把两组都判给备机，备机装载并开始服务，<b>游戏服不重发非幂等请求、靠路由刷新自己恢复</b>。</li>
 *   <li><b>手工切回 → 零丢数</b>：原节点以<b>新端口</b>重新注册并重启（旧端口的进程已经没了），
 *       再对它发起优雅切主。切回前在备机上写 N 条 {@code e2e.slow}，切回时备机刷库，
 *       断言 {@code 刷库条数 >= 已应答条数}（守恒关系）—— 少一个就说明有写在刷库之后才落地。</li>
 * </ol>
 *
 * <h2>为什么必须两段串起来</h2>
 * 只验自动接管，得到的是「备机能接」；只验切回，得到的是「切主不丢数」。串起来才能验到
 * <b>「崩溃后接管的那个新主，也能被正常切回」</b>——即接管拿到的租约代次与后续切主的代次校验
 * 是同一条链，不会出现「自动接管后手工切不动」（代次没推进 / 方案没重发布）的死角。
 *
 * <h2>它不验什么</h2>
 * 崩溃瞬间在跑的那条写：强杀时它既没被应答也没被刷库，生产语义是「客户端会拿到失败、由业务补偿」，
 * 网关契约明确<b>不自动重发</b>（跨服操作可能不幂等）。本用例只断言游戏服<b>观测到了</b>这次失败
 * 并靠刷新恢复，不去断言那条写的命运。
 *
 * <p>缺省跳过：见 {@link CrossServerDbTestSupport#open()}。
 */
public class AutoFailoverSwitchbackCrossServerTest {

    private static final long READY_TIMEOUT_MS = 60_000L;

    /** 自动接管窗口：租约 TTL 15s + 宽限 10s + 看门狗 3s 粒度 + 备机拿指派 2s + 装载 + 游戏服刷新 2s。 */
    private static final long FAILOVER_TIMEOUT_MS = 180_000L;

    /** 手工切回窗口：优雅切主（fence + 刷库 + 排屏障）+ 新主装载 + 游戏服刷新。 */
    private static final long SWITCHBACK_TIMEOUT_MS = 150_000L;

    /** 切回前在备机上写的条数（每条都必须在刷库结果里看得到）。 */
    private static final int WRITES_BEFORE_SWITCHBACK = 5;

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
    public void crashedOwnerShouldBeTakenOverAndThenSwitchedBackWithoutDataLoss() throws Exception {
        String purpose = CrossServerDbTestSupport.newPurpose();
        purposes.add(purpose);
        String primaryNode = CrossServerDbTestSupport.newNodeId("cross-core-1");
        String standbyNode = CrossServerDbTestSupport.newNodeId("cross-core-2");
        nodeIds.add(primaryNode);
        nodeIds.add(standbyNode);
        int primaryPort = CrossServerDbTestSupport.freePort();
        int standbyPort = CrossServerDbTestSupport.freePort();

        // 1) 铺场景：一台 PRIMARY + 一台 STANDBY，每台最多 2 组 → 两组都落在主上，备机装 0 组。
        JdbcCrossNodeStore nodes = new JdbcCrossNodeStore(dataSource);
        CrossServerDbTestSupport.Scenario scenario = CrossServerDbTestSupport.prepareWithStandby(dataSource, nodes,
                purpose, new CrossServerDbTestSupport.NodeSpec(primaryNode, "127.0.0.1", primaryPort),
                new CrossServerDbTestSupport.NodeSpec(standbyNode, "127.0.0.1", standbyPort), 2);
        assertTrue("本用例要求两组都在主上（备机只等着接管），实际方案：" + scenario.placement().placements(),
                scenario.placement().placements().stream()
                        .allMatch(group -> group.ownerNodeId().equals(primaryNode)));
        List<Integer> primaryGroups = scenario.groupsOwnedBy(primaryNode);
        int movedGroup = primaryGroups.get(0);
        int siblingGroup = primaryGroups.get(1);
        int movedZone = scenario.memberZoneOf(movedGroup);
        int siblingZone = scenario.memberZoneOf(siblingGroup);

        // 2) 控制面：独立进程。租约 TTL 15s / 宽限 10s / 看门狗 3s —— 崩溃后约 25~30 秒判给备机。
        int controlPort = CrossServerDbTestSupport.freePort();
        ChildProcess control = startControlPlane(purpose, controlPort);
        children.add(control);

        // 3) 两台跨服宿主：主装 2 组、备装 0 组。备机带状态文件（切回时它要刷库）。
        Path primaryState = Path.of("target", "auto-failover", primaryNode + ".state");
        Path standbyState = Path.of("target", "auto-failover", standbyNode + ".state");
        Started primary = startHost(primaryNode, purpose, primaryPort, controlPort, "PRIMARY", primaryState);
        Started standby = startHost(standbyNode, purpose, standbyPort, controlPort, "STANDBY", standbyState);
        children.add(primary.process());
        children.add(standby.process());
        assertEquals("主应当装 2 组（其实装了 " + primary.shards() + " 组）\n" + primary.process().allOutput(),
                2, primary.shards());
        assertEquals("备机此时应当装 0 组（承载铺排只挑 PRIMARY）", 0, standby.shards());

        // 4) 游戏服：独立进程，只看控制面地址。刷新间隔 2 秒（崩溃后没有 NOT_OWNER 可用，只能靠周期刷新）。
        ChildProcess gameServer = startGameServer(purpose, controlPort, List.of(movedZone, siblingZone));
        children.add(gameServer);
        String ready = gameServer.awaitLine(GameServerCrossCallProbe.READY_PREFIX, READY_TIMEOUT_MS);
        assertTrue("游戏服网关必须覆盖本用例的 purpose（就绪行：" + ready + "）", ready.contains(purpose));

        await("游戏服把 zone " + movedZone + " 路由到主", FAILOVER_TIMEOUT_MS,
                () -> hasCall(gameServer, movedZone, "status", "OK", "owner", primaryNode,
                        "group", Integer.toString(movedGroup), "echo", Integer.toString(movedZone)));
        await("游戏服把 zone " + siblingZone + " 路由到主", FAILOVER_TIMEOUT_MS,
                () -> hasCall(gameServer, siblingZone, "status", "OK", "owner", primaryNode,
                        "group", Integer.toString(siblingGroup), "echo", Integer.toString(siblingZone)));

        JdbcShardLeaseStore leases = new JdbcShardLeaseStore(dataSource);
        long epochBefore = leaseOf(leases, primaryNode, movedGroup).ownerEpoch();
        long siblingEpochBefore = leaseOf(leases, primaryNode, siblingGroup).ownerEpoch();

        // 5) 崩溃：强杀主进程（没有关闭钩子 → 不刷库、不打 STOPPED，租约只能靠超时失效）。
        primary.process().kill();
        assertFalse("强杀后主进程必须已经不在了", primary.process().isAlive());
        assertFalse("强杀不该走到优雅停机（出现 STOPPED 就说明关闭钩子跑了，这条用例就验错了东西）",
                primary.process().outputContains("[CrossServerHost] STOPPED "));

        // 6) 自动接管：两组都必须判给备机，代次推进。
        await("控制面把第 " + movedGroup + " 组判给备机（代次 > " + epochBefore + "）", FAILOVER_TIMEOUT_MS,
                () -> leaseOwnerEpoch(leases, standbyNode, movedGroup) > epochBefore,
                () -> "控制面最后 60 行：\n" + tail(control.lines(), 60)
                        + "\n备机最后 60 行：\n" + tail(standby.process().lines(), 60));
        await("控制面把第 " + siblingGroup + " 组判给备机（代次 > " + siblingEpochBefore + "）", FAILOVER_TIMEOUT_MS,
                () -> leaseOwnerEpoch(leases, standbyNode, siblingGroup) > siblingEpochBefore);

        // 7) 备机装载两组。
        await("备机装载第 " + movedGroup + " 组", FAILOVER_TIMEOUT_MS,
                () -> standby.process().outputContains(TestFeatureModule.LOADED_PREFIX + movedGroup));
        await("备机装载第 " + siblingGroup + " 组", FAILOVER_TIMEOUT_MS,
                () -> standby.process().outputContains(TestFeatureModule.LOADED_PREFIX + siblingGroup));

        // 8) 游戏服在崩溃窗口里必须观测到失败（证明它真的打到了死掉的主，而不是「什么都没发」）。
        assertTrue("游戏服应当在崩溃窗口里打出过失败调用（否则这一段什么都没验到）",
                countFailedCalls(gameServer, movedZone) >= 1);

        // 9) 游戏服自己恢复：刷新后的调用打到备机，代次已推进（网关不重发，恢复完全靠刷新）。
        await("游戏服刷新后打到备机（第 " + movedGroup + " 组，代次 > " + epochBefore + "）", FAILOVER_TIMEOUT_MS,
                () -> hasCall(gameServer, movedZone, "status", "OK", "owner", standbyNode,
                        "group", Integer.toString(movedGroup), "echo", Integer.toString(movedZone))
                        && latestCall(gameServer, movedZone)
                        .filter(fields -> epochOf(fields) > epochBefore).isPresent(),
                () -> "游戏服最后 40 行：\n" + tail(gameServer.lines(), 40)
                        + "\n备机最后 40 行：\n" + tail(standby.process().lines(), 40));
        await("游戏服把另一组也刷新到备机", FAILOVER_TIMEOUT_MS,
                () -> latestCall(gameServer, siblingZone)
                        .filter(fields -> "OK".equals(fields.get("status")))
                        .filter(fields -> standbyNode.equals(fields.get("owner")))
                        .isPresent());

        // 10) 原节点重启：新端口重新注册（旧端口已随进程消失），角色仍是 PRIMARY。
        int restartedPort = CrossServerDbTestSupport.freePort();
        nodes.registerOrHeartbeat(new CrossNodeInfo(primaryNode, CrossNodeRole.PRIMARY, CrossNodeStatus.UP,
                Set.of("default"), Set.of(purpose), 1, "127.0.0.1", restartedPort, 1L),
                System.currentTimeMillis());
        Started restarted = startHost(primaryNode, purpose, restartedPort, controlPort, "PRIMARY",
                Path.of("target", "auto-failover", primaryNode + "-restarted.state"));
        children.add(restarted.process());
        assertEquals("重启后的原主此时应当装 0 组（租约还在备机手上）", 0, restarted.shards());

        // 11) 切回前先写 N 条：这些写必须出现在备机的刷库结果里（守恒关系）。
        CrossServerClient toStandby = CrossServerClient.connect("127.0.0.1", standbyPort, 10_000L);
        PlacementControlClient controlClient = CrossServerDbTestSupport.control("127.0.0.1", controlPort);
        try {
            int acked = 0;
            for (int i = 0; i < WRITES_BEFORE_SWITCHBACK; i++) {
                CrossServerClient.Reply reply = toStandby.call(purpose, scenario.snapshotVersion(), movedGroup,
                        movedZone, "e2e.slow", new byte[0]);
                if (reply.ok()) {
                    acked++;
                }
            }
            assertEquals("切回前的写必须全部被受理", WRITES_BEFORE_SWITCHBACK, acked);

            // 12) 手工切回：把接管来的那一组交给重启后的原主（优雅切主，非强切）。
            long epochAfterTakeover = leaseOwnerEpoch(leases, standbyNode, movedGroup);
            PlacementControlClient.SwitchoverResult accepted = controlClient.switchover(
                    new ShardKey(purpose, scenario.snapshotVersion(), movedGroup), epochAfterTakeover,
                    primaryNode, "e2e", "自动接管后手工切回", false);
            assertTrue("切回请求必须被接受（自动接管拿到的代次必须能被后续切主校验通过），实际："
                    + accepted.message(), accepted.accepted());
            assertEquals("优雅切回这一步只应置 MIGRATING", "MIGRATING", accepted.state());

            await("重启后的原主装载第 " + movedGroup + " 组", SWITCHBACK_TIMEOUT_MS,
                    () -> restarted.process().outputContains(TestFeatureModule.LOADED_PREFIX + movedGroup),
                    () -> "备机最后 60 行：\n" + tail(standby.process().lines(), 60)
                            + "\n原主最后 60 行：\n" + tail(restarted.process().lines(), 60));

            // 13) 零丢数：备机刷库看到的条数 >= 已应答条数（少一个就说明有写在刷库之后才落地）。
            long flushed = lastFlushedCount(standbyState);
            assertTrue("切回刷库必须包含切回前受理的全部写：flushed=" + flushed + "，acked=" + acked
                            + "\n备机最后 40 行：\n" + tail(standby.process().lines(), 40),
                    flushed >= acked);

            // 14) 游戏服跟着刷新到原主，代次再次推进（切回后的代次 > 接管时的代次）。
            await("游戏服刷新后打到重启的原主（代次 > " + epochAfterTakeover + "）", SWITCHBACK_TIMEOUT_MS,
                    () -> hasCall(gameServer, movedZone, "status", "OK", "owner", primaryNode,
                            "group", Integer.toString(movedGroup), "echo", Integer.toString(movedZone))
                            && latestCall(gameServer, movedZone)
                            .filter(fields -> epochOf(fields) > epochAfterTakeover).isPresent(),
                    () -> "游戏服最后 40 行：\n" + tail(gameServer.lines(), 40)
                            + "\n原主最后 40 行：\n" + tail(restarted.process().lines(), 40));

            // 15) 另一组不受牵连：切回只动被点名的那一组，备机继续服务另一组。
            assertTrue("切回后备机必须仍在服务另一组",
                    toStandby.call(purpose, scenario.snapshotVersion(), siblingGroup, siblingZone,
                            "e2e.ping", new byte[]{5}).ok());

            // 16) 活着的四台都还在（切回不是「换一台起、把旧的关掉」）。
            assertTrue("备机必须还活着（它只是不再持有那一组）", standby.process().isAlive());
            assertTrue("重启的原主必须活着", restarted.process().isAlive());
            assertEquals("控制面 / 备机 / 重启的原主 / 游戏服 必须是四个不同的 JVM",
                    4, distinctPids(control, standby.process(), restarted.process(), gameServer));
        } finally {
            toStandby.close();
            controlClient.close();
        }
    }

    // ------------------------------------------------------------------ 装配

    /** 起好的子进程 + 它 READY 行里解析出的端口与分片数。 */
    record Started(ChildProcess process, int port, int shards) {
    }

    private ChildProcess startControlPlane(String purpose, int grpcPort) throws Exception {
        Path dir = Path.of("target", "auto-failover", "control");
        Files.createDirectories(dir);
        Properties database = databaseProperties();
        Path config = dir.resolve("publish.properties");
        StringBuilder text = new StringBuilder(512);
        text.append(KEY_PURPOSE).append('=').append(purpose).append('\n');
        text.append(KEY_ZONE).append("=UTC\n");
        text.append(KEY_PERIOD_DAYS).append("=7\n");
        text.append("leadTimeMs=3600000\n");
        text.append("prepareByMs=600000\n");
        // 周期发布拉远：本用例只要「服务能力 + 看门狗接管」，不要它顺手发布新版本改掉准备的数据。
        text.append(KEY_TICK_INTERVAL_MS).append("=600000\n");
        text.append(KEY_GRPC_PORT).append('=').append(grpcPort).append('\n');
        text.append(KEY_PLACEMENT).append("=true\n");
        text.append(KEY_LEASE_TTL_MS).append("=15000\n");
        text.append(KEY_FAILOVER_GRACE_MS).append("=10000\n");
        text.append(KEY_WATCHDOG_INTERVAL_MS).append("=3000\n");
        text.append("url=").append(database.getProperty("url")).append('\n');
        text.append("user=").append(database.getProperty("user")).append('\n');
        text.append("password=").append(database.getProperty("password", "")).append('\n');
        text.append("driver=").append(database.getProperty("driver", "")).append('\n');
        text.append("directory.url=").append(database.getProperty("url")).append('\n');
        Files.writeString(config, text.toString(), StandardCharsets.UTF_8);

        Path argFile = ChildProcess.writeArgFile(dir.resolve("control.args"), null,
                com.zyd.game.rpc.warzone.publish.WarZonePublishProcess.class.getName(), List.of(
                        "--config=" + config.toAbsolutePath(),
                        "--seconds=600"));
        return ChildProcess.start(argFile, ChildProcess.CONTROL_PLANE_READY, READY_TIMEOUT_MS);
    }

    private Started startHost(String nodeId, String purpose, int port, int controlPort, String role,
                              Path stateFile) throws Exception {
        Path dir = Path.of("target", "auto-failover", nodeId + "-" + port);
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
                "role=" + role,
                "deadlineMs=5000",
                "leaseTtlMs=15000",
                "renewIntervalMs=2000",
                "fenceLeadMs=3000",
                ""), StandardCharsets.UTF_8);
        List<String> extra = new java.util.ArrayList<>();
        if (stateFile != null) {
            Files.createDirectories(stateFile.getParent());
            extra.add("-D" + TestFeatureModule.STATE_FILE_PROPERTY + "=" + stateFile.toAbsolutePath());
        }
        Path argFile = ChildProcess.writeArgFileWithExtra(dir.resolve("child.args"), purpose, extra,
                CrossServerBootstrap.class.getName(), List.of(
                        "--config=" + config.toAbsolutePath(),
                        "--seconds=600"));
        ChildProcess child = ChildProcess.start(argFile, ChildProcess.CROSS_SERVER_READY, READY_TIMEOUT_MS);
        String ready = child.awaitLine(ChildProcess.CROSS_SERVER_READY, 1_000L);
        return new Started(child, child.intField(ready, "listenPort="), child.intField(ready, "shards="));
    }

    /**
     * 起第四台进程（游戏服）。
     *
     * <p>{@code refreshIntervalMs=2000}：崩溃后原主不会回 {@code NOT_OWNER}（它直接没了），
     * 恢复只能靠周期刷新，所以这里<b>不能</b>像切主用例那样把它拉长。
     */
    private ChildProcess startGameServer(String purpose, int controlPort, List<Integer> zones) throws Exception {
        Path dir = Path.of("target", "auto-failover", "game-server");
        Files.createDirectories(dir);
        Path config = dir.resolve("router.properties");
        Files.writeString(config, String.join("\n",
                "control.host=127.0.0.1",
                "control.port=" + controlPort,
                "purposes=" + purpose,
                "deadlineMs=5000",
                "refreshIntervalMs=2000",
                ""), StandardCharsets.UTF_8);
        // argfile 里反斜杠是转义符：路径必须用正斜杠，否则属性值会被吃掉。
        String routerPath = config.toAbsolutePath().toString().replace('\\', '/');
        Path argFile = ChildProcess.writeArgFileWithExtra(dir.resolve("game-server.args"), null,
                List.of("-D" + com.zyd.game.gameserver.crossserver.CrossServerRouterGatewayConfig
                                .CONFIG_PATH_PROPERTY + "=" + routerPath),
                GameServerCrossCallProbe.class.getName(), List.of(
                        "--purpose=" + purpose,
                        "--zones=" + zones.stream().map(String::valueOf).collect(Collectors.joining(",")),
                        "--intervalMs=400",
                        "--seconds=600"));
        return ChildProcess.start(argFile, GameServerCrossCallProbe.READY_PREFIX, READY_TIMEOUT_MS);
    }

    /** 用例自己的库配置（控制面要自己连库，所以得把三项抄进它的 properties）。 */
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

    // ------------------------------------------------------------------ 工具

    private static ShardLease leaseOf(JdbcShardLeaseStore leases, String nodeId, int groupIndex) {
        return leases.leasesOf(nodeId).stream()
                .filter(lease -> lease.groupIndex() == groupIndex)
                .findFirst()
                .orElseThrow(() -> new AssertionError(nodeId + " 上找不到第 " + groupIndex + " 组的租约"));
    }

    /** 该节点上某组的租约代次；还没拿到这一组就返回 -1（让 await 能一直等下去而不是抛异常）。 */
    private static long leaseOwnerEpoch(JdbcShardLeaseStore leases, String nodeId, int groupIndex) {
        return leases.leasesOf(nodeId).stream()
                .filter(lease -> lease.groupIndex() == groupIndex)
                .mapToLong(ShardLease::ownerEpoch)
                .findFirst()
                .orElse(-1L);
    }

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

    /** 传入的进程必须是互不相同的 JVM（否则「独立部署」这个前提没被验到）；返回去重后的个数。 */
    private static int distinctPids(ChildProcess... processes) {
        long self = ProcessHandle.current().pid();
        Set<Long> pids = new HashSet<>();
        for (ChildProcess process : processes) {
            assertTrue("子进程必须还活着（pid=" + process.pid() + "）", process.isAlive());
            assertTrue("子进程 pid=" + process.pid() + " 不能等于测试 JVM 自己", process.pid() != self);
            assertTrue("进程 pid=" + process.pid() + " 重复了（必须是各自独立的 JVM）", pids.add(process.pid()));
        }
        return pids.size();
    }
    private interface Condition {
        boolean met() throws Exception;
    }

    private static void await(String what, long timeoutMs, Condition condition) throws Exception {
        await(what, timeoutMs, condition, null);
    }

    private static void await(String what, long timeoutMs, Condition condition,
                               java.util.function.Supplier<String> diagnostics) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (System.nanoTime() < deadline) {
            if (condition.met()) {
                return;
            }
            Thread.sleep(200L);
        }
        throw new AssertionError("等 " + timeoutMs + "ms 仍不满足：" + what
                + (diagnostics == null ? "" : "\n" + diagnostics.get()));
    }

    /** 游戏服打出的 CALL 行里，该 zone 的最新一条。 */
    private static Optional<Map<String, String>> latestCall(ChildProcess gameServer, int zone) {
        List<String> lines = gameServer.lines();
        for (int i = lines.size() - 1; i >= 0; i--) {
            Map<String, String> fields = callFields(lines.get(i));
            if (fields != null && Integer.toString(zone).equals(fields.get("zone"))) {
                return Optional.of(fields);
            }
        }
        return Optional.empty();
    }

    /** 该 zone 是否出现过满足全部给定键值对的一条 CALL 行（历史匹配，不要求是最新一条）。 */
    private static boolean hasCall(ChildProcess gameServer, int zone, String... expectations) {
        for (String line : gameServer.lines()) {
            Map<String, String> fields = callFields(line);
            if (fields == null || !Integer.toString(zone).equals(fields.get("zone"))) {
                continue;
            }
            boolean matched = true;
            for (int i = 0; i < expectations.length; i += 2) {
                if (!expectations[i + 1].equals(fields.get(expectations[i]))) {
                    matched = false;
                    break;
                }
            }
            if (matched) {
                return true;
            }
        }
        return false;
    }

    /** 该 zone 上没拿到服务端结论的调用条数（崩溃窗口的观测证据）。 */
    private static int countFailedCalls(ChildProcess gameServer, int zone) {
        int count = 0;
        for (String line : gameServer.lines()) {
            Map<String, String> fields = callFields(line);
            if (fields != null && Integer.toString(zone).equals(fields.get("zone"))
                    && !"OK".equals(fields.get("status"))) {
                count++;
            }
        }
        return count;
    }

    /** 从 CALL 行取代次：路由缺失时是 {@code -}，不能直接 {@code parseLong}（会抛异常而不是等待）。 */
    private static long epochOf(Map<String, String> fields) {
        String raw = fields.get("epoch");
        if (raw == null || "-".equals(raw)) {
            return -1L;
        }
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException e) {
            return -1L;
        }
    }

    private static String tail(List<String> lines, int count) {
        return String.join("\n", lines.subList(Math.max(0, lines.size() - count), lines.size()));
    }

    private static Map<String, String> callFields(String line) {
        if (!line.startsWith(GameServerCrossCallProbe.CALL_PREFIX)) {
            return null;
        }
        Map<String, String> fields = new LinkedHashMap<>();
        for (String token : line.substring(GameServerCrossCallProbe.CALL_PREFIX.length()).trim().split("\\s+")) {
            int eq = token.indexOf('=');
            if (eq > 0) {
                fields.put(token.substring(0, eq), token.substring(eq + 1));
            }
        }
        return fields;
    }
}