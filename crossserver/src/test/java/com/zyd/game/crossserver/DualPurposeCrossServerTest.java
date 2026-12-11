package com.zyd.game.crossserver;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import javax.sql.DataSource;

import org.junit.After;
import org.junit.BeforeClass;
import org.junit.Test;

import com.zyd.game.gameserver.crossserver.CrossServerRouterGatewayConfig;
import com.zyd.game.misc.warzone.WarZone;
import com.zyd.game.misc.warzone.placement.CrossNodeInfo;
import com.zyd.game.misc.warzone.placement.CrossNodeRole;
import com.zyd.game.misc.warzone.placement.CrossNodeStatus;
import com.zyd.game.rpc.warzone.store.JdbcCrossNodeStore;

/**
 * <b>双 purpose 端到端</b>（多 JVM 验收场景 1）：<b>同一批节点</b>上同时托管活动 A 与活动 B，
 * 两个用途的组在同一个跨服宿主进程里各装各的，游戏服按 {@code (purpose, zoneId)} 精确命中。
 *
 * <h2>它证明什么</h2>
 * <ol>
 *   <li><b>一个进程托管两个 purpose</b>：两台宿主的配置都是 {@code purposes=A,B}，
 *       就绪行与装载行都要报出两个用途（各 purpose 一套 {@code FeatureRuntime} 与 Actor 派发器，
 *       互不共用状态）；</li>
 *   <li><b>路由按用途隔离</b>：同一个 {@code zoneId} 在两个用途下属于<b>不同</b>的组、
 *       由<b>不同</b>的宿主承载 —— 这是「精确命中」唯一有说服力的判据。若路由表把两个用途
 *       混成一张，这条断言会立刻红（同一 zone 只会命中一个 owner）；</li>
 *   <li><b>互不牵连</b>：两个用途在同一进程里同时接客，任何一边的组装载与服务都不影响另一边。</li>
 * </ol>
 *
 * <h2>两个用途「装法不同」是刻意的</h2>
 * 活动 A 每台最多 1 组（两组分开），活动 B 每台最多 2 组（两组同机）。两种装法不同，
 * 同一 zone 在两个用途下的 owner 就必然不同；否则「精确命中」与「随便命中」在现象上无法区分。
 *
 * <h2>为什么第二个玩法模块只在本用例的 classpath 里</h2>
 * 宿主按 {@code ServiceLoader} 发现玩法，并要求「发现的每个模块的 purpose 都在配置里」。
 * 把 {@link TestFeatureModuleB} 写进公共 services 文件，会让只配了一个 purpose 的既有用例
 * 全部启动失败（宿主的校验本身是对的）。所以这里给子进程额外追加一个私有目录，见 {@link #modulesDir}。
 *
 * <h2>它不验什么</h2>
 * 拒绝码、切主与刷新契约由 {@link FourProcessEndToEndTest} 覆盖；
 * 本用例只回答「两个用途在一批节点上能不能各自精确命中」。
 *
 * <p>缺省跳过：见 {@link CrossServerDbTestSupport#open()}。
 */
public class DualPurposeCrossServerTest {

    private static final long READY_TIMEOUT_MS = 60_000L;

    private static final long ROUTE_TIMEOUT_MS = 120_000L;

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

    /** 只含 {@link TestFeatureModuleB} 注册文件的私有 classpath 目录（见类注释）。 */
    private static Path modulesDir;

    private final List<String> purposes = new CopyOnWriteArrayList<>();

    private final List<String> nodeIds = new CopyOnWriteArrayList<>();

    private final List<ChildProcess> children = new CopyOnWriteArrayList<>();

    @BeforeClass
    public static void openDatabase() throws Exception {
        dataSource = CrossServerDbTestSupport.open();
        modulesDir = Path.of("target", "dual-purpose-modules").toAbsolutePath();
        Path services = modulesDir.resolve("META-INF/services/com.zyd.game.crossserver.CrossFeatureModule");
        Files.createDirectories(services.getParent());
        Files.writeString(services, TestFeatureModuleB.class.getName() + "\n", StandardCharsets.UTF_8);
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
    public void twoPurposesOnSameNodesShouldRoutePrecisely() throws Exception {
        String purposeA = CrossServerDbTestSupport.newPurpose();
        String purposeB = CrossServerDbTestSupport.newPurpose();
        purposes.add(purposeA);
        purposes.add(purposeB);
        String nodeA = CrossServerDbTestSupport.newNodeId("cross-a");
        String nodeB = CrossServerDbTestSupport.newNodeId("cross-b");
        nodeIds.add(nodeA);
        nodeIds.add(nodeB);
        int portA = CrossServerDbTestSupport.freePort();
        int portB = CrossServerDbTestSupport.freePort();

        JdbcCrossNodeStore nodes = new JdbcCrossNodeStore(dataSource);
        CrossServerDbTestSupport.Scenario a = CrossServerDbTestSupport.prepare(dataSource, nodes, purposeA,
                new CrossServerDbTestSupport.NodeSpec(nodeA, "127.0.0.1", portA),
                new CrossServerDbTestSupport.NodeSpec(nodeB, "127.0.0.1", portB), 1);
        CrossServerDbTestSupport.Scenario b = CrossServerDbTestSupport.prepare(dataSource, nodes, purposeB,
                new CrossServerDbTestSupport.NodeSpec(nodeA, "127.0.0.1", portA),
                new CrossServerDbTestSupport.NodeSpec(nodeB, "127.0.0.1", portB), 2);
        assertEquals("活动 A 两组必须落到两台不同机器", 2,
                a.placement().placements().stream().map(group -> group.ownerNodeId()).distinct().count());
        // prepare 每次只按一个用途登记节点目录；这里把「两台都装了两个用途」写回去，
        // 否则续租会被「节点没启用这个用途」拒绝（现象是宿主被 FENCE）。
        registerBothPurposes(nodes, nodeA, portA, purposeA, purposeB);
        registerBothPurposes(nodes, nodeB, portB, purposeA, purposeB);

        int zoneDiff = -1;
        for (int zone : new int[] {1, 2, 3, 4}) {
            if (!ownerOf(a, zone).equals(ownerOf(b, zone))) {
                zoneDiff = zone;
                break;
            }
        }
        assertNotEquals("两个用途装法不同，必须存在一个 zone 落到不同 owner（否则本用例证明不了隔离）",
                -1, zoneDiff);

        // 1) 控制面：独立进程（查询按 purpose 入参，一张控制面同时服务两个用途）。
        int controlPort = CrossServerDbTestSupport.freePort();
        ChildProcess control = startControlPlane(purposeA, controlPort);
        children.add(control);

        // 2) 两台跨服宿主：都配 purposes=A,B，各装两个用途的组。
        Started hostA = startHost(nodeA, purposeA, purposeB, portA, controlPort);
        Started hostB = startHost(nodeB, purposeA, purposeB, portB, controlPort);
        children.add(hostA.process());
        children.add(hostB.process());
        assertTrue("A 的就绪行必须报出两个用途（实际：" + hostA.ready() + "）",
                hostA.ready().contains(purposeA) && hostA.ready().contains(purposeB));
        assertTrue("B 的就绪行必须报出两个用途（实际：" + hostB.ready() + "）",
                hostB.ready().contains(purposeA) && hostB.ready().contains(purposeB));
        assertEquals("A 装的分片数必须等于两个用途里归它的组数之和（实际输出：\n"
                + hostA.process().allOutput() + "）",
                a.groupsOwnedBy(nodeA).size() + b.groupsOwnedBy(nodeA).size(), hostA.shards());
        assertEquals("B 装的分片数必须等于两个用途里归它的组数之和（实际输出：\n"
                + hostB.process().allOutput() + "）",
                a.groupsOwnedBy(nodeB).size() + b.groupsOwnedBy(nodeB).size(), hostB.shards());

        // 3) 游戏服：独立进程，网关同时覆盖两个用途。
        ChildProcess gameServer = startGameServer(purposeA, purposeB, controlPort);
        children.add(gameServer);
        String ready = gameServer.awaitLine(GameServerCrossCallProbe.READY_PREFIX, READY_TIMEOUT_MS);
        assertTrue("游戏服网关必须同时覆盖两个用途（就绪行：" + ready + "）",
                ready.contains(purposeA) && ready.contains(purposeB));

        assertFourDistinctJvms(control, hostA.process(), hostB.process(), gameServer);

        // 4) 两个用途的组都装进了各自的宿主进程（同一进程内两套运行时互不共用）。
        assertLoaded(hostA.process(), purposeA, a.groupsOwnedBy(nodeA));
        assertLoaded(hostA.process(), purposeB, b.groupsOwnedBy(nodeA));
        assertLoaded(hostB.process(), purposeA, a.groupsOwnedBy(nodeB));
        assertLoaded(hostB.process(), purposeB, b.groupsOwnedBy(nodeB));

        // 5) 精确命中：同一个 zone 在两个用途下打到不同宿主、不同组，且负载原样回来。
        final int diffZone = zoneDiff;
        final int groupA = groupOf(a, diffZone);
        final int groupB = groupOf(b, diffZone);
        final String ownerA = ownerOf(a, diffZone);
        final String ownerB = ownerOf(b, diffZone);
        await("活动 A 把 zone " + diffZone + " 打到 " + ownerA + "（第 " + groupA + " 组）", ROUTE_TIMEOUT_MS,
                () -> hasCall(gameServer, purposeA, diffZone, "status", "OK", "owner", ownerA,
                        "group", Integer.toString(groupA), "echo", Integer.toString(diffZone)),
                () -> "游戏服最后 40 行：\n" + tail(gameServer.lines(), 40));
        await("活动 B 把 zone " + diffZone + " 打到 " + ownerB + "（第 " + groupB + " 组）", ROUTE_TIMEOUT_MS,
                () -> hasCall(gameServer, purposeB, diffZone, "status", "OK", "owner", ownerB,
                        "group", Integer.toString(groupB), "echo", Integer.toString(diffZone)),
                () -> "游戏服最后 40 行：\n" + tail(gameServer.lines(), 40));

        // 6) 互不牵连：两个用途的每一组都在持续成功（不是「一边活了、另一边被挤掉」）。
        for (int zone : new int[] {1, 2, 3, 4}) {
            int aZone = zone;
            int aGroup = groupOf(a, aZone);
            String aOwner = ownerOf(a, aZone);
            await("活动 A zone " + aZone + " 持续成功", ROUTE_TIMEOUT_MS,
                    () -> hasCall(gameServer, purposeA, aZone, "status", "OK", "owner", aOwner,
                            "group", Integer.toString(aGroup)),
                    () -> "游戏服最后 40 行：\n" + tail(gameServer.lines(), 40));
            int bGroup = groupOf(b, aZone);
            String bOwner = ownerOf(b, aZone);
            await("活动 B zone " + aZone + " 持续成功", ROUTE_TIMEOUT_MS,
                    () -> hasCall(gameServer, purposeB, aZone, "status", "OK", "owner", bOwner,
                            "group", Integer.toString(bGroup)),
                    () -> "游戏服最后 40 行：\n" + tail(gameServer.lines(), 40));
        }
    }

    // ------------------------------------------------------------------ 装配

    /** 起好的子进程 + 就绪行里解析出的端口、分片数与原始就绪行。 */
    record Started(ChildProcess process, int port, int shards, String ready) {
    }

    /** 把「这台节点同时启用两个用途」写回节点目录（代次沿用 prepare 的 1，只前进不后退）。 */
    private void registerBothPurposes(JdbcCrossNodeStore nodes, String nodeId, int port,
                                      String purposeA, String purposeB) {
        nodes.registerOrHeartbeat(new CrossNodeInfo(nodeId, CrossNodeRole.PRIMARY, CrossNodeStatus.UP,
                Set.of("default"), Set.of(purposeA, purposeB), 1, "127.0.0.1", port, 1L),
                CrossServerDbTestSupport.BASIS_MS + 460L);
    }

    /**
     * 起控制面（发布进程）。
     *
     * <p>它只配一个 {@code purpose}：查询接口按入参的 purpose 读库，一张控制面就能同时服务两个用途；
     * 而发布循环配的是 {@code tickIntervalMs=600000}（本用例不要它顺手发布新版本改掉准备好的数据）。
     */
    private ChildProcess startControlPlane(String purpose, int grpcPort) throws Exception {
        Path dir = Path.of("target", "dual-purpose", "control");
        Files.createDirectories(dir);
        Properties database = databaseProperties();
        Path config = dir.resolve("publish.properties");
        StringBuilder text = new StringBuilder(512);
        text.append(KEY_PURPOSE).append('=').append(purpose).append('\n');
        text.append(KEY_ZONE).append("=UTC\n");
        text.append(KEY_PERIOD_DAYS).append("=7\n");
        text.append("leadTimeMs=3600000\n");
        text.append("prepareByMs=600000\n");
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

    /**
     * 起一台跨服宿主，<b>同时托管两个用途</b>。
     *
     * <p>第二个用途的 purpose 值必须显式转发成子进程的 {@code -D}：子进程是独立 JVM，
     * 父进程的系统属性不会继承。第二个模块的注册文件则来自 {@link #modulesDir}。
     */
    private Started startHost(String nodeId, String purposeA, String purposeB, int port, int controlPort)
            throws Exception {
        Path dir = Path.of("target", "dual-purpose", nodeId);
        Files.createDirectories(dir);
        Path config = dir.resolve("crossserver.properties");
        Files.writeString(config, String.join("\n",
                "nodeId=" + nodeId,
                "purposes=" + purposeA + "," + purposeB,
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
        Path argFile = ChildProcess.writeArgFileWithClasspath(dir.resolve("child.args"), purposeA,
                List.of("-D" + TestFeatureModuleB.PURPOSE_PROPERTY_B + "=" + purposeB),
                List.of(modulesDir.toString()),
                CrossServerBootstrap.class.getName(),
                List.of("--config=" + config.toAbsolutePath(), "--seconds=300"));
        ChildProcess child = ChildProcess.start(argFile, ChildProcess.CROSS_SERVER_READY, READY_TIMEOUT_MS);
        String ready = child.awaitLine(ChildProcess.CROSS_SERVER_READY, 1_000L);
        return new Started(child, child.intField(ready, "listenPort="), child.intField(ready, "shards="), ready);
    }

    /** 起游戏服（第四台进程）：网关同时覆盖两个用途，按 {@code (purpose, zone)} 打两个用途的 4 个 zone。 */
    private ChildProcess startGameServer(String purposeA, String purposeB, int controlPort) throws Exception {
        Path dir = Path.of("target", "dual-purpose", "game-server");
        Files.createDirectories(dir);
        Path config = dir.resolve("router.properties");
        Files.writeString(config, String.join("\n",
                "control.host=127.0.0.1",
                "control.port=" + controlPort,
                "purposes=" + purposeA + "," + purposeB,
                "deadlineMs=5000",
                // 拉长周期刷新：本用例只验「按用途精确命中」，不验 NOT_OWNER 触发的刷新。
                "refreshIntervalMs=30000",
                ""), StandardCharsets.UTF_8);
        // argfile 里反斜杠是转义符：路径必须用正斜杠，否则属性值会被吃掉。
        String routerPath = config.toAbsolutePath().toString().replace('\\', '/');
        Path argFile = ChildProcess.writeArgFileWithExtra(dir.resolve("game-server.args"), null,
                List.of("-D" + CrossServerRouterGatewayConfig.CONFIG_PATH_PROPERTY + "=" + routerPath),
                GameServerCrossCallProbe.class.getName(), List.of(
                        "--purpose=" + purposeA,
                        "--zones=1,2,3,4",
                        "--purpose2=" + purposeB,
                        "--zones2=1,2,3,4",
                        // 活动 B 的玩法把操作名加了 .b 后缀：一个进程里两个模块的操作登记进同一张表，
                        // 撞名会被宿主拒绝启动（见 TestFeatureModuleB.operations()）。
                        "--operation2=e2e.ping.b",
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

    private static int groupOf(CrossServerDbTestSupport.Scenario scenario, int zoneId) {
        for (WarZone warZone : scenario.snapshot().warZones()) {
            if (warZone.zoneIds().contains(zoneId)) {
                return warZone.ref().groupIndex();
            }
        }
        throw new AssertionError("快照里没有 zone " + zoneId);
    }

    private static String ownerOf(CrossServerDbTestSupport.Scenario scenario, int zoneId) {
        int group = groupOf(scenario, zoneId);
        return scenario.placement().placements().stream()
                .filter(placement -> placement.groupIndex() == group)
                .findFirst().orElseThrow().ownerNodeId();
    }

    /** 宿主必须打出「装了某个用途的某一组」的装载行（{@code LOADED_PREFIX} 后面带 purpose 字段）。 */
    private static void assertLoaded(ChildProcess host, String purpose, List<Integer> groups) throws Exception {
        for (int group : groups) {
            await("宿主装载 " + purpose + " 第 " + group + " 组", ROUTE_TIMEOUT_MS,
                    () -> host.outputContains(TestFeatureModule.LOADED_PREFIX + group + " purpose=" + purpose),
                    () -> "宿主最后 40 行：\n" + tail(host.lines(), 40));
        }
    }

    private interface Condition {
        boolean met() throws Exception;
    }

    private static void await(String what, long timeoutMs, Condition condition) throws Exception {
        await(what, timeoutMs, condition, null);
    }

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

    /** 该用途的该 zone 是否出现过满足全部给定键值对的一条 CALL 行（历史匹配，不要求最新）。 */
    private static boolean hasCall(ChildProcess gameServer, String purpose, int zone, String... expectations) {
        for (String line : gameServer.lines()) {
            Map<String, String> fields = callFields(line);
            if (fields == null || !purpose.equals(fields.get("purpose"))
                    || !Integer.toString(zone).equals(fields.get("zone"))) {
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