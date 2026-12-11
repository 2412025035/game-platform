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
import java.util.stream.Collectors;

import javax.sql.DataSource;

import org.junit.After;
import org.junit.BeforeClass;
import org.junit.Test;

import com.zyd.game.gameserver.crossserver.CrossServerRouterGateway;
import com.zyd.game.gameserver.crossserver.CrossServerRouterGatewayConfig;
import com.zyd.game.misc.warzone.placement.ShardKey;
import com.zyd.game.misc.warzone.placement.ShardLease;
import com.zyd.game.rpc.warzone.PlacementControlClient;
import com.zyd.game.rpc.warzone.store.JdbcCrossNodeStore;
import com.zyd.game.rpc.warzone.store.JdbcShardLeaseStore;

/**
 * <b>四进程端到端</b>：控制面 + 两台跨服宿主 + <b>一台游戏服</b>，四台全是独立 JVM。
 *
 * <h2>它多证明了什么</h2>
 * 三进程用例（{@link ThreeProcessCrossServerTest}）的调用方是测试进程里的
 * {@code CrossServerClient} —— 那是「跨服之间怎么调」的视角，不是<b>游戏服</b>的视角。
 * 生产上跨服分片真正的调用方是游戏服的 {@code CrossServerRouterGateway}，它的路由表来自
 * 控制面的 gRPC，而<b>装配方式由系统属性决定</b>（{@code -Dcom.zyd.game.crossserver.routerConfigPath}）。
 * 这一层只有真的起一台 JVM、真的喂一份配置文件、真的让控制面在另一个进程里，才成立。
 *
 * <h2>它断言的两条契约</h2>
 * <ol>
 *   <li><b>路由正确</b>：游戏服按 {@code (purpose, zoneId)} 算出的 owner 就是承载该组的进程，
 *       请求落到那台进程并被回显（{@code e2e.ping} 回显负载，所以「打对了」与「通了」一起证明）；</li>
 *   <li><b>切主后自我修正</b>：原主停接客回 {@code NOT_OWNER} → 游戏服<b>限频</b>触发一次路由刷新
 *       （不自动重发原请求）→ 刷新后的下一次调用打到新主并成功。这条把「只有 {@code NOT_OWNER}
 *       会触发刷新」这条拒绝码契约（{@code VERSION_MISMATCH} 不会）落到了真实进程上。</li>
 * </ol>
 *
 * <h2>为什么刷新间隔故意调得很长</h2>
 * 游戏服网关配置 {@code refreshIntervalMs=30000}：这样「切主后能恢复」<b>只能</b>由
 * {@code NOT_OWNER} 触发的那次刷新完成。若把周期刷新调到 1 秒，用例红了也分不清是
 * 「{@code NOT_OWNER} 契约生效」还是「周期刷新恰好救场」。
 *
 * <h2>它不验什么</h2>
 * 交接对账（stateDigest 不一致时的回退）不在本用例范围：测试玩法缺省不产出摘要
 * （{@code digestMode=none}），交接退化为只靠顺序保证。对账行为由
 * {@link HandoffVerifyCrossServerTest} 与 {@link HandoffConsistencyCrossServerTest} 覆盖。
 *
 * <p>缺省跳过：见 {@link CrossServerDbTestSupport#open()}。
 */
public class FourProcessEndToEndTest {

    private static final long READY_TIMEOUT_MS = 60_000L;

    /** 切主窗口的上限：原主下一次续租（2s）+ 刷库上报 + 新主拿指派（最坏 30s）+ 装载 + 游戏服刷新。 */
    private static final long HANDOFF_TIMEOUT_MS = 120_000L;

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
    public void gameServerGatewayShouldFollowPlacementAcrossSwitchover() throws Exception {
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
        assertEquals("两组必须落到两台不同机器", 2, scenario.placement().placements().stream()
                .map(group -> group.ownerNodeId()).distinct().count());
        int movedGroup = scenario.groupOwnedBy(nodeA);
        int otherGroup = scenario.groupOwnedBy(nodeB);
        int movedZone = scenario.memberZoneOf(movedGroup);
        int otherZone = scenario.memberZoneOf(otherGroup);

        // 1) 控制面：独立进程（它自己连库，跨服侧不碰库）。
        int controlPort = CrossServerDbTestSupport.freePort();
        ChildProcess control = startControlPlane(purpose, controlPort);
        children.add(control);

        // 2) 两台跨服宿主：各自独立进程，各装 1 组。
        Started hostA = startHost(nodeA, purpose, portA, controlPort);
        Started hostB = startHost(nodeB, purpose, portB, controlPort);
        children.add(hostA.process());
        children.add(hostB.process());
        assertEquals("A 应当只装 1 组（其实装了 " + hostA.shards() + " 组）\n" + hostA.process().allOutput(),
                1, hostA.shards());
        assertEquals("B 应当只装 1 组（其实装了 " + hostB.shards() + " 组）\n" + hostB.process().allOutput(),
                1, hostB.shards());

        // 3) 游戏服：独立进程，跨服网关按控制面地址自行拉表。
        ChildProcess gameServer = startGameServer(purpose, controlPort, List.of(movedZone, otherZone));
        children.add(gameServer);
        String ready = gameServer.awaitLine(GameServerCrossCallProbe.READY_PREFIX, READY_TIMEOUT_MS);
        assertTrue("游戏服网关必须覆盖本用例的 purpose（就绪行：" + ready + "）", ready.contains(purpose));

        assertFourDistinctJvms(control, hostA.process(), hostB.process(), gameServer);

        // 4) 路由正确：游戏服算出的 owner 必须就是承载该组的进程，且请求被回显。
        await("游戏服把 zone " + movedZone + " 路由到 A（第 " + movedGroup + " 组）", HANDOFF_TIMEOUT_MS,
                () -> hasCall(gameServer, movedZone, "status", "OK", "owner", nodeA,
                        "group", Integer.toString(movedGroup), "echo", Integer.toString(movedZone)));
        await("游戏服把 zone " + otherZone + " 路由到 B（第 " + otherGroup + " 组）", HANDOFF_TIMEOUT_MS,
                () -> hasCall(gameServer, otherZone, "status", "OK", "owner", nodeB,
                        "group", Integer.toString(otherGroup), "echo", Integer.toString(otherZone)));

        // 5) 切主：优雅切主（非强切），把 A 的那一组交给 B。
        ShardKey key = new ShardKey(purpose, scenario.snapshotVersion(), movedGroup);
        JdbcShardLeaseStore leases = new JdbcShardLeaseStore(dataSource);
        long epochBefore = leaseOf(leases, nodeA, movedGroup).ownerEpoch();
        PlacementControlClient controlClient = CrossServerDbTestSupport.control("127.0.0.1", controlPort);
        try {
            PlacementControlClient.SwitchoverResult accepted = controlClient.switchover(key, epochBefore, nodeB,
                    "e2e", "四进程用例：切走一组验证游戏服路由刷新", false);
            assertTrue("切主请求必须被接受，实际：" + accepted.message(), accepted.accepted());
            assertEquals("优雅切主这一步只应置 MIGRATING（写还没转手）", "MIGRATING", accepted.state());

            // 6) 原主停接客：游戏服这一侧必须看到「打给了 A 但被拒」——证明拒绝码被透传，没被网关吞掉。
            await("游戏服收到原主 A 的 NOT_OWNER", HANDOFF_TIMEOUT_MS,
                    () -> hasCall(gameServer, movedZone, "reason", "NOT_OWNER", "owner", nodeA));

            // 7) 限频刷新被触发：网关只在 NOT_OWNER 上刷新，且 1 秒内最多一次。
            await("网关因 NOT_OWNER 触发一次路由刷新", HANDOFF_TIMEOUT_MS,
                    () -> notOwnerRefreshEvents(gameServer) >= 1);

            // 8) 新主装载并接管：刷新后的调用打到 B，代次已推进。
            await("B 装载第 " + movedGroup + " 组", HANDOFF_TIMEOUT_MS,
                    () -> hostB.process().outputContains(TestFeatureModule.LOADED_PREFIX + movedGroup),
                    () -> "A 最后 60 行：\n" + tail(hostA.process().lines(), 60)
                            + "\nB 最后 60 行：\n" + tail(hostB.process().lines(), 60)
                            + "\n控制面最后 60 行：\n" + tail(control.lines(), 60));
            await("游戏服刷新后打到新主 B（代次 > " + epochBefore + "）", HANDOFF_TIMEOUT_MS,
                    () -> hasCall(gameServer, movedZone, "status", "OK", "owner", nodeB,
                            "group", Integer.toString(movedGroup), "echo", Integer.toString(movedZone))
                            && latestCall(gameServer, movedZone)
                            .filter(fields -> epochOf(fields) > epochBefore)
                            .isPresent(),
                    () -> "游戏服最后 40 行：\n" + tail(gameServer.lines(), 40)
                            + "\nB 最后 40 行：\n" + tail(hostB.process().lines(), 40));

            // 9) 限频契约：刷新次数不能超过 NOT_OWNER 次数（1 秒最多一次，绝不每次失败都刷）。
            int notOwnerCalls = countCalls(gameServer, movedZone, "reason", "NOT_OWNER");
            int refreshEvents = notOwnerRefreshEvents(gameServer);
            assertTrue("NOT_OWNER 至少出现一次（否则这一步什么都没验）", notOwnerCalls >= 1);
            assertTrue("刷新次数 " + refreshEvents + " 不该超过 NOT_OWNER 次数 " + notOwnerCalls
                    + "（限频未生效会让一次批量失败把控制面打满）", refreshEvents <= notOwnerCalls);

            // 10) 另一组不受牵连：切主只动被点名的那一组。
            await("切主后另一组仍由 B 正常服务", HANDOFF_TIMEOUT_MS,
                    () -> latestCall(gameServer, otherZone)
                            .filter(fields -> "OK".equals(fields.get("status")))
                            .filter(fields -> nodeB.equals(fields.get("owner")))
                            .isPresent());
            assertFalse("原主进程必须还活着（只是不再服务那一组）",
                    hostA.process().outputContains("[CrossServerHost] STOPPED "));
        } finally {
            controlClient.close();
        }
    }
    // ------------------------------------------------------------------ 装配

    /** 起好的子进程 + 它 READY 行里解析出的端口与分片数。 */
    record Started(ChildProcess process, int port, int shards) {
    }

    private ChildProcess startControlPlane(String purpose, int grpcPort) throws Exception {
        Path dir = Path.of("target", "four-process", "control");
        Files.createDirectories(dir);
        Properties database = databaseProperties();
        Path config = dir.resolve("publish.properties");
        StringBuilder text = new StringBuilder(512);
        text.append(KEY_PURPOSE).append('=').append(purpose).append('\n');
        text.append(KEY_ZONE).append("=UTC\n");
        text.append(KEY_PERIOD_DAYS).append("=7\n");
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
        text.append("directory.url=").append(database.getProperty("url")).append('\n');
        Files.writeString(config, text.toString(), StandardCharsets.UTF_8);

        Path argFile = ChildProcess.writeArgFile(dir.resolve("control.args"), null,
                com.zyd.game.rpc.warzone.publish.WarZonePublishProcess.class.getName(), List.of(
                        "--config=" + config.toAbsolutePath(),
                        "--seconds=300"));
        return ChildProcess.start(argFile, ChildProcess.CONTROL_PLANE_READY, READY_TIMEOUT_MS);
    }

    private Started startHost(String nodeId, String purpose, int port, int controlPort) throws Exception {
        Path dir = Path.of("target", "four-process", nodeId);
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
                        "--seconds=300"));
        ChildProcess child = ChildProcess.start(argFile, ChildProcess.CROSS_SERVER_READY, READY_TIMEOUT_MS);
        String ready = child.awaitLine(ChildProcess.CROSS_SERVER_READY, 1_000L);
        return new Started(child, child.intField(ready, "listenPort="), child.intField(ready, "shards="));
    }

    /**
     * 起第四台进程（游戏服）。
     *
     * <p>它<b>只</b>拿到控制面地址：网关自己去拉战区快照、承载方案与节点目录，
     * 于是「路由是控制面给的」这件事在进程边界上就成立了。
     *
     * <p>{@code refreshIntervalMs=30000}：故意拉长，让恢复只能由 {@code NOT_OWNER} 触发的那次刷新完成。
     */
    private ChildProcess startGameServer(String purpose, int controlPort, List<Integer> zones) throws Exception {
        Path dir = Path.of("target", "four-process", "game-server");
        Files.createDirectories(dir);
        Path config = dir.resolve("router.properties");
        Files.writeString(config, String.join("\n",
                "control.host=127.0.0.1",
                "control.port=" + controlPort,
                "purposes=" + purpose,
                "deadlineMs=5000",
                "refreshIntervalMs=30000",
                ""), StandardCharsets.UTF_8);
        // argfile 里反斜杠是转义符：路径必须用正斜杠，否则属性值会被吃掉。
        String routerPath = config.toAbsolutePath().toString().replace('\\', '/');
        Path argFile = ChildProcess.writeArgFileWithExtra(dir.resolve("game-server.args"), null,
                List.of("-D" + CrossServerRouterGatewayConfig.CONFIG_PATH_PROPERTY + "=" + routerPath),
                GameServerCrossCallProbe.class.getName(), List.of(
                        "--purpose=" + purpose,
                        "--zones=" + zones.stream().map(String::valueOf).collect(Collectors.joining(",")),
                        "--intervalMs=400",
                        "--seconds=300"));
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

    /** 四台进程必须真的是四个不同的 JVM（否则「独立部署」这个前提没被验到）。 */
    private static void assertFourDistinctJvms(ChildProcess... children) {
        long self = ProcessHandle.current().pid();
        Set<Long> pids = new HashSet<>();
        for (ChildProcess child : children) {
            assertTrue("子进程必须还活着（pid=" + child.pid() + "）", child.isAlive());
            long pid = child.pid();
            assertTrue("子进程 pid=" + pid + " 不能等于测试 JVM 自己", pid != self);
            assertTrue("四台必须是四个不同进程，pid=" + pid + " 重复了", pids.add(pid));
        }
        assertEquals("必须正好四台独立进程", 4, pids.size());
    }

    private interface Condition {
        boolean met() throws Exception;
    }

    private static void await(String what, long timeoutMs, Condition condition) throws Exception {
        await(what, timeoutMs, condition, null);
    }

    /** 同 {@link #await(String, long, Condition)}，失败时把 {@code diagnostics} 拼进消息（否则只能猜）。 */
    private static void await(String what, long timeoutMs, Condition condition,
                               java.util.function.Supplier<String> diagnostics) throws Exception {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(timeoutMs);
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

    /** 该 zone 出现某键值对的 CALL 行次数。 */
    private static int countCalls(ChildProcess gameServer, int zone, String key, String value) {
        int count = 0;
        for (String line : gameServer.lines()) {
            Map<String, String> fields = callFields(line);
            if (fields != null && Integer.toString(zone).equals(fields.get("zone"))
                    && value.equals(fields.get(key))) {
                count++;
            }
        }
        return count;
    }

    /** 网关因 {@code NOT_OWNER} 触发刷新的次数（看事件行，不看 {@code refreshCount}：周期刷新也会加它）。 */
    private static int notOwnerRefreshEvents(ChildProcess gameServer) {
        int count = 0;
        for (String line : gameServer.lines()) {
            if (line.startsWith(GameServerCrossCallProbe.LOG_PREFIX)
                    && line.contains(" event=" + CrossServerRouterGateway.EVENT_NOT_OWNER + " ")) {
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

    /** 取尾部若干行（失败诊断用）。 */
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