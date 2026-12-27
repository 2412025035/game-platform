package com.zyd.game.crossserver;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import javax.sql.DataSource;

import org.junit.After;
import org.junit.Assume;
import org.junit.BeforeClass;
import org.junit.Test;

import com.zyd.game.misc.match.RedisMatchQueueStore;
import com.zyd.game.misc.match.StoredMatchIntent;
import com.zyd.game.rpc.crossserver.CrossServerClient;
import com.zyd.game.rpc.match.MatchCalls;
import com.zyd.game.rpc.match.MatchJoinCodec;
import com.zyd.game.rpc.match.MatchJoinReply;
import com.zyd.game.rpc.match.MatchJoinRequest;
import com.zyd.game.rpc.match.RoomCalls;
import com.zyd.game.rpc.match.RoomCreateCodec;
import com.zyd.game.rpc.match.RoomCreateReply;
import com.zyd.game.rpc.match.RoomCreateRequest;
import com.zyd.game.rpc.match.RoomEnterCodec;
import com.zyd.game.rpc.match.RoomEnterReply;
import com.zyd.game.rpc.match.RoomEnterRequest;
import com.zyd.game.rpc.warzone.store.JdbcCrossNodeStore;
import com.zyd.game.rpc.warzone.store.JdbcShardLeaseStore;
import com.zyd.game.redis.RedisManager;
import com.zyd.game.redis.RedisNode;
import com.zyd.game.redis.RedisNodeSpec;

/**
 * <b>A6-4 混沌：真实多进程下强杀跨服宿主，验证故障接管后的业务语义</b>。
 *
 * <h2>两个场景（真库 + 真控制面看门狗 + 真 Redis + 真 {@code ddz-room}/{@code ddz-match} 模块）</h2>
 * <ol>
 *   <li><b>房间承载节点被强杀</b>：主节点（PRIMARY）承载 {@code ddz-room} 两组，备机（STANDBY）待命。
 *       先在其上建房、进 3 人；{@code destroyForcibly()} 强杀主进程后，控制面看门狗在租约过期 + 宽限期后
 *       把组判给备机（代次 +1）。断言：老房间按「内存态不跨重启」丢弃 —— 备机上进老房回
 *       {@code ROOM_NOT_FOUND}；旧代次路由回 {@code NOT_OWNER}；新代次可以正常建房 / 进房；
 *       崩溃窗口里直连死节点的调用明确失败。</li>
 *   <li><b>匹配节点被强杀</b>：{@code ddz-match} 主节点排队 2 人（队列在 Redis）；强杀主进程后，
 *       备机接管同组。断言：队列在节点死后仍在 Redis；第三人加入备机即凑齐（{@code position=0}）、
 *       队列清空 —— 匹配进度不随节点丢失。</li>
 * </ol>
 *
 * <h2>它不验什么</h2>
 * 断房后的玩家补偿 / 重开策略属于产品规则（规划里明确「断裂即结算/解散需产品定策略」）；
 * 结算幂等重投的端到端由 {@code SettlementForwardingPortTest} 与游戏服侧用例覆盖。
 *
 * <p><b>缺省跳过</b>：需要真库（{@code -Dwarzone.db.properties}）与真 Redis
 * （{@code -Dtest.redis.host} / {@code -Dtest.redis.port}），缺任一项整类跳过，不假绿。
 * 租约 TTL 15s + 宽限 10s + 看门狗 3s，单场景约 25–35s。
 */
public class CrossServerNodeChaosTest {

    private static final long READY_TIMEOUT_MS = 60_000L;

    /** 自动接管窗口（租约 TTL + 宽限 + 看门狗 + 备机装载）。 */
    private static final long FAILOVER_TIMEOUT_MS = 150_000L;

    private static final String PURPOSE_ROOM = RoomCalls.PURPOSE;

    private static final String PURPOSE_MATCH = MatchCalls.PURPOSE;

    private static DataSource dataSource;

    private final List<String> purposes = new CopyOnWriteArrayList<>();

    private final List<String> nodeIds = new CopyOnWriteArrayList<>();

    private final List<ChildProcess> children = new CopyOnWriteArrayList<>();

    private final List<CrossServerClient> clients = new CopyOnWriteArrayList<>();

    @BeforeClass
    public static void openDatabase() throws SQLException {
        dataSource = CrossServerDbTestSupport.open();
    }

    @After
    public void cleanUp() throws SQLException {
        for (CrossServerClient client : clients) {
            try {
                client.close();
            } catch (RuntimeException ignored) {
                // 清理不掩盖主流程结果
            }
        }
        clients.clear();
        for (ChildProcess child : children) {
            child.close();
        }
        children.clear();
        CrossServerDbTestSupport.cleanUp(dataSource, purposes, nodeIds);
        purposes.clear();
        nodeIds.clear();
    }

    @Test
    public void killedRoomOwnerLosesInMemoryRoomsAndStandbyTakesOver() throws Exception {
        String redis = requireRedis();
        ChaosEnv env = prepare(PURPOSE_ROOM, redis);

        CrossServerClient toPrimary = client(env.primaryPort);
        // 1) 主节点上建房 + 进 3 人（路径 A，带当前代次）。
        String oldRoom = createRoom(toPrimary, env, "m-chaos-old", 100L);
        long epochBefore = leaseOwnerEpoch(env.group);
        for (int i = 0; i < 3; i++) {
            RoomEnterReply entered = enter(toPrimary, env, oldRoom, 100L + i, env.zone, epochBefore);
            assertTrue("主节点进房应成功：" + entered, entered.joined());
            assertEquals(i, entered.seat());
        }

        // 2) 强杀主节点（无关闭钩子；租约只能靠超时失效）。
        env.primary.kill();
        assertFalse("强杀后主进程必须已不在", env.primary.isAlive());
        assertFalse("强杀不该走优雅停机", env.primary.outputContains("[CrossServerHost] STOPPED "));

        // 崩溃窗口：直连已死节点明确失败（客户端拿到错误，不是假装成功）。
        boolean observedFailure = false;
        try {
            CrossServerClient.Reply probe = toPrimary.call(PURPOSE_ROOM, env.snapshotVersion, env.group, env.zone,
                    RoomCalls.OPERATION_ENTER, enterPayload(oldRoom, 200L, env.zone, epochBefore));
            observedFailure = !probe.ok();
        } catch (RuntimeException e) {
            observedFailure = true;
        }
        assertTrue("崩溃窗口里调用死节点必须被观测为失败（否则这段没验到东西）", observedFailure);

        // 3) 控制面看门狗在租约过期 + 宽限后把组判给备机，代次推进。
        await("控制面把组判给备机（租约过期接管）", FAILOVER_TIMEOUT_MS,
                () -> leaseOwnerEpoch(env.group) > epochBefore,
                () -> "主节点输出：\n" + tail(env.primary.lines(), 30)
                        + "\n备机输出：\n" + tail(env.standby.lines(), 60));
        long epochAfter = leaseOwnerEpoch(env.group);

        // 4) 备机装载单元并可服务（老房间按内存态不跨重启丢失 -> ROOM_NOT_FOUND）。
        CrossServerClient toStandby = client(env.standbyPort);
        RoomEnterReply oldRoomOnStandby = awaitRoomNotFound(toStandby, env, oldRoom, epochAfter);

        assertFalse("旧房在新主上应为 ROOM_NOT_FOUND", oldRoomOnStandby.joined());
        assertEquals("老房间不随租约迁移（内存态不跨重启）",
                "ROOM_NOT_FOUND", oldRoomOnStandby.resultCode());

        // 5) 旧代次路由（崩溃前看到的 epoch）被拒为 NOT_OWNER；新代次正常建房 / 进房。
        String newRoom = createRoom(toStandby, env, "m-chaos-new", 300L);
        RoomEnterReply staleEpoch = enter(toStandby, env, newRoom, 201L, env.zone, epochBefore);
        assertFalse(staleEpoch.joined());
        assertEquals("旧代次必须回 NOT_OWNER 让调用方刷新路由", "NOT_OWNER", staleEpoch.resultCode());

        for (int i = 0; i < 3; i++) {
            RoomEnterReply entered = enter(toStandby, env, newRoom, 300L + i, env.zone, epochAfter);
            assertTrue("新主上应能用新代次进新房：" + entered, entered.joined());
            assertEquals(i, entered.seat());
        }
        System.out.println(String.format(
                "[chaos-test] scenario=room-owner-killed group=%d zone=%d epoch %d->%d "
                        + "oldRoom=%s -> ROOM_NOT_FOUND on standby, newRoom=%s seats=OK",
                env.group, env.zone, epochBefore, epochAfter, oldRoom, newRoom));
    }

    @Test
    public void killedMatchOwnerKeepsQueueInRedisAndStandbyCompletesTable() throws Exception {
        String redis = requireRedis();
        ChaosEnv env = prepare(PURPOSE_MATCH, redis);
        String[] redisTarget = redis.split(":");
        RedisNode node = redisNode("chaos_match_" + Long.toHexString(System.nanoTime()),
                redisTarget[0], Integer.parseInt(redisTarget[1]));
        RedisMatchQueueStore queue = new RedisMatchQueueStore(node);
        String scope = "g" + env.group;
        String queueKey = RedisMatchQueueStore.key(scope, "doudizhu", 0);

        CrossServerClient toPrimary = client(env.primaryPort);
        // 1) 主节点上排队 2 人（同组两个区服）。
        List<Integer> zones = zoneIdsOf(env);
        long now = System.currentTimeMillis();
        MatchJoinReply first = matchJoin(toPrimary, env, 501L, zones.get(0), now);
        MatchJoinReply second = matchJoin(toPrimary, env, 502L, zones.get(1), now + 1);
        assertTrue(first.accepted());
        assertEquals("第一人排队位置 1", 1, first.position());
        assertTrue(second.accepted());
        assertEquals("第二人排队位置 2", 2, second.position());
        assertEquals("匹配队列按组隔离键：" + queueKey, 2, queue.snapshot(scope, "doudizhu", 0, 10).size());

        // 2) 强杀匹配节点。
        long epochBefore = leaseOwnerEpoch(env.group);
        env.primary.kill();
        assertFalse(env.primary.isAlive());
        assertEquals("节点死后队列仍在 Redis（匹配进度不丢）", 2,
                queue.snapshot(scope, "doudizhu", 0, 10).size());

        // 3) 等备机拿到租约并装载。
        await("控制面把匹配组判给备机", FAILOVER_TIMEOUT_MS,
                () -> leaseOwnerEpoch(env.group) > epochBefore,
                () -> "主节点输出：\n" + tail(env.primary.lines(), 30)
                        + "\n备机输出：\n" + tail(env.standby.lines(), 60));

        // 4) 第三人打到备机：前两人还在队列里，应立刻凑成一桌（position=0）并清空队列。
        CrossServerClient toStandby = client(env.standbyPort);
        MatchJoinReply third = awaitMatchJoinMatched(toStandby, env, 503L, zones.get(0), now + 2);
        assertTrue("第三人应能凑齐一桌（前两人在 Redis 里）", third.accepted());
        assertEquals("凑齐回 position=0（已入桌）", 0, third.position());
        List<StoredMatchIntent> remaining = queue.snapshot(scope, "doudizhu", 0, 10);
        assertTrue("成桌后队列应清空，实际剩 " + remaining.size(), remaining.isEmpty());
        System.out.println(String.format(
                "[chaos-test] scenario=match-owner-killed group=%d zones=%s queuedBefore=2 "
                        + "survivedRedis=true thirdJoinPosition=%d remaining=%d",
                env.group, zones, third.position(), remaining.size()));
    }

    // ------------------------------------------------------------------ 场景夹具

    private static final class ChaosEnv {
        long snapshotVersion;
        int group;
        int zone;
        int primaryPort;
        int standbyPort;
        ChildProcess primary;
        ChildProcess standby;

        List<Integer> zones = new ArrayList<>();
    }

    private ChaosEnv prepare(String purpose, String redis) throws Exception {
        purposes.add(purpose);
        String primaryNode = CrossServerDbTestSupport.newNodeId("chaos-a");
        String standbyNode = CrossServerDbTestSupport.newNodeId("chaos-b");
        nodeIds.add(primaryNode);
        nodeIds.add(standbyNode);
        int primaryPort = CrossServerDbTestSupport.freePort();
        int standbyPort = CrossServerDbTestSupport.freePort();

        // 清掉同 purpose 的历史行（真实模块 purpose 固定，不能随机化），保证铺场景干净。
        CrossServerDbTestSupport.cleanUp(dataSource, List.of(purpose), List.of());

        JdbcCrossNodeStore nodes = new JdbcCrossNodeStore(dataSource);
        CrossServerDbTestSupport.Scenario scenario = CrossServerDbTestSupport.prepareWithStandby(dataSource, nodes,
                purpose, new CrossServerDbTestSupport.NodeSpec(primaryNode, "127.0.0.1", primaryPort),
                new CrossServerDbTestSupport.NodeSpec(standbyNode, "127.0.0.1", standbyPort), 2);
        List<Integer> primaryGroups = scenario.groupsOwnedBy(primaryNode);
        assertTrue("本用例要求组都落在主节点上（备机只待命），实际：" + scenario.placement().placements(),
                primaryGroups.size() == 2);

        int controlPort = CrossServerDbTestSupport.freePort();
        ChildProcess control = startControlPlane(purpose, controlPort);
        children.add(control);

        ChaosEnv env = new ChaosEnv();
        env.snapshotVersion = scenario.snapshotVersion();
        env.group = primaryGroups.get(0);
        env.zone = scenario.memberZoneOf(env.group);
        for (var warZone : scenario.snapshot().warZones()) {
            if (warZone.ref().groupIndex() == env.group) {
                env.zones = List.copyOf(warZone.zoneIds());
            }
        }
        env.primaryPort = primaryPort;
        env.standbyPort = standbyPort;
        env.primary = startHost(primaryNode, purpose, primaryPort, controlPort, "PRIMARY", redis);
        env.standby = startHost(standbyNode, purpose, standbyPort, controlPort, "STANDBY", redis);
        children.add(env.primary);
        children.add(env.standby);
        assertEquals("主节点应装 2 组", 2, shardsOf(env.primary));
        assertEquals("备机此时应装 0 组", 0, shardsOf(env.standby));
        return env;
    }

    private int shardsOf(ChildProcess child) throws Exception {
        String ready = child.awaitLine(ChildProcess.CROSS_SERVER_READY, 1_000L);
        return child.intField(ready, "shards=");
    }

    private List<Integer> zoneIdsOf(ChaosEnv env) {
        return env.zones;
    }

    private ChildProcess startControlPlane(String purpose, int grpcPort) throws Exception {
        Path dir = Path.of("target", "chaos", "control-" + grpcPort);
        Files.createDirectories(dir);
        Properties database = databaseProperties();
        Path config = dir.resolve("publish.properties");
        StringBuilder text = new StringBuilder(512);
        text.append("purpose=").append(purpose).append('\n');
        text.append("zone=UTC\n");
        text.append("periodDays=7\n");
        text.append("leadTimeMs=3600000\n");
        text.append("prepareByMs=600000\n");
        text.append("tickIntervalMs=600000\n");
        text.append("grpcPort=").append(grpcPort).append('\n');
        text.append("placement=true\n");
        text.append("leaseTtlMs=15000\n");
        text.append("failoverGraceMs=10000\n");
        text.append("watchdogIntervalMs=3000\n");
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

    private ChildProcess startHost(String nodeId, String purpose, int port, int controlPort, String role,
                                   String redis) throws Exception {
        String[] redisTarget = redis.split(":");
        Path dir = Path.of("target", "chaos", nodeId + "-" + port);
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
                "matchQueue.redis.host=" + redisTarget[0],
                "matchQueue.redis.port=" + redisTarget[1],
                "matchQueue.redis.db=0",
                ""), StandardCharsets.UTF_8);
        // TestFeatureModule 也在测试 classpath 的 services 文件里且必须给 -D purpose；
        // 给一个不在 config.purposes 里的占位值，让 Bootstrap 过滤掉它，只装真实模块。
        // 协议目录用 -D 指到仓库 proto/（子进程工作目录是模块目录，默认 proto/ 不在那里）。
        Path argFile = ChildProcess.writeArgFileWithExtra(dir.resolve("child.args"), "chaos-aux-unused",
                List.of("-D" + CrossServerBootstrap.PROP_PROTO_DIR + "="
                        + repoProtoDir().toString().replace('\\', '/')),
                CrossServerBootstrap.class.getName(), List.of(
                        "--config=" + config.toAbsolutePath(),
                        "--seconds=600"));
        return ChildProcess.start(argFile, ChildProcess.CROSS_SERVER_READY, READY_TIMEOUT_MS);
    }

    private static Path repoProtoDir() {
        Path dir = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        for (int depth = 0; depth < 6 && dir != null; depth++) {
            for (Path candidate : List.of(dir.resolve("proto"), dir.resolve("game-platform").resolve("proto"))) {
                if (Files.isDirectory(candidate)) {
                    return candidate;
                }
            }
            dir = dir.getParent();
        }
        throw new AssertionError("找不到 proto 目录（从 " + System.getProperty("user.dir") + " 向上找）");
    }

    private static Properties databaseProperties() throws Exception {
        String path = System.getProperty("warzone.db.properties");
        if (path == null || path.isBlank()) {
            path = System.getProperty("platform.db.properties");
        }
        Assume.assumeTrue("需要 -Dwarzone.db.properties", path != null && !path.isBlank());
        Properties properties = new Properties();
        try (InputStream in = Files.newInputStream(Path.of(path))) {
            properties.load(in);
        }
        properties.setProperty("url", CrossServerDbTestSupport.withDatabase(
                properties.getProperty("url"), "platform_warzone"));
        return properties;
    }

    private static String requireRedis() {
        String host = System.getProperty("test.redis.host");
        String port = System.getProperty("test.redis.port");
        Assume.assumeTrue("需要 -Dtest.redis.host / -Dtest.redis.port 指向真 Redis，跳过混沌用例",
                host != null && !host.isBlank() && port != null && !port.isBlank());
        return host.trim() + ":" + port.trim();
    }

    // ------------------------------------------------------------------ 调用与断言助手

    private CrossServerClient client(int port) {
        CrossServerClient client = CrossServerClient.connect("127.0.0.1", port, 5_000L);
        clients.add(client);
        return client;
    }

    private long leaseOwnerEpoch(int group) {
        JdbcShardLeaseStore leases = new JdbcShardLeaseStore(dataSource);
        for (String nodeId : nodeIds) {
            long epoch = leases.leasesOf(nodeId).stream()
                    .filter(lease -> lease.groupIndex() == group)
                    .mapToLong(lease -> lease.ownerEpoch())
                    .findFirst().orElse(-1L);
            if (epoch > 0) {
                return epoch;
            }
        }
        return -1L;
    }

    private static byte[] roomCreatePayload(String matchId, String roomType, long ownerUserId) {
        return new RoomCreateCodec().encodeRequest(new Object[] {
                new RoomCreateRequest("chaos-create:" + matchId, matchId, roomType, ownerUserId)});
    }

    private static byte[] enterPayload(String roomId, long userId, int zoneId, long leaseEpoch) {
        return new RoomEnterCodec().encodeRequest(new Object[] {
                new RoomEnterRequest("chaos-enter:" + userId, userId, zoneId, roomId, "doudizhu", leaseEpoch)});
    }

    private String createRoom(CrossServerClient client, ChaosEnv env, String matchId, long ownerUserId) {
        CrossServerClient.Reply reply = client.call(PURPOSE_ROOM, env.snapshotVersion, env.group, env.zone,
                RoomCalls.OPERATION_CREATE, roomCreatePayload(matchId, "doudizhu", ownerUserId));
        assertTrue("room.create 调用应成功：" + reply.status() + " / " + reply.message(), reply.ok());
        RoomCreateReply created = (RoomCreateReply) new RoomCreateCodec().decodeReply(reply.payload());
        assertTrue("room.create 应建房成功：" + created, created.created());
        return created.roomId();
    }

    private RoomEnterReply enter(CrossServerClient client, ChaosEnv env, String roomId, long userId, int zoneId,
                                 long leaseEpoch) {
        CrossServerClient.Reply reply = client.call(PURPOSE_ROOM, env.snapshotVersion, env.group, env.zone,
                RoomCalls.OPERATION_ENTER, enterPayload(roomId, userId, zoneId, leaseEpoch));
        assertTrue("room.enter 调用应成功（路由到持有者）：" + reply.status() + " / " + reply.message(),
                reply.ok());
        return (RoomEnterReply) new RoomEnterCodec().decodeReply(reply.payload());
    }

    /** 等备机接管后服务：重试 room.enter，直到返回 ROOM_NOT_FOUND（说明单元已装载、旧房不在）。 */
    private RoomEnterReply awaitRoomNotFound(CrossServerClient standby, ChaosEnv env, String oldRoom,
                                             long epochAfter) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(FAILOVER_TIMEOUT_MS);
        RuntimeException last = null;
        while (System.nanoTime() < deadline) {
            try {
                CrossServerClient.Reply reply = standby.call(PURPOSE_ROOM, env.snapshotVersion, env.group,
                        env.zone, RoomCalls.OPERATION_ENTER, enterPayload(oldRoom, 200L, env.zone, epochAfter));
                if (reply.ok()) {
                    RoomEnterReply decoded = (RoomEnterReply) new RoomEnterCodec().decodeReply(reply.payload());
                    if ("ROOM_NOT_FOUND".equals(decoded.resultCode())) {
                        return decoded;
                    }
                }
            } catch (RuntimeException e) {
                last = e;
            }
            Thread.sleep(200L);
        }
        throw new AssertionError("备机接管后迟迟不能服务（未收到 ROOM_NOT_FOUND）"
                + (last == null ? "" : "：" + last) + "\n备机输出：\n" + tail(env.standby.lines(), 60));
    }

    private MatchJoinReply matchJoin(CrossServerClient client, ChaosEnv env, long userId, int zoneId, long at) {
        CrossServerClient.Reply reply = client.call(PURPOSE_MATCH, env.snapshotVersion, env.group, zoneId,
                MatchCalls.OPERATION_JOIN, matchJoinPayload(userId, zoneId, at));
        assertTrue("match.join 调用应成功：" + reply.status() + " / " + reply.message(), reply.ok());
        return (MatchJoinReply) new MatchJoinCodec().decodeReply(reply.payload());
    }

    private MatchJoinReply awaitMatchJoinMatched(CrossServerClient standby, ChaosEnv env, long userId,
                                                 int zoneId, long at) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(FAILOVER_TIMEOUT_MS);
        RuntimeException last = null;
        while (System.nanoTime() < deadline) {
            try {
                CrossServerClient.Reply reply = standby.call(PURPOSE_MATCH, env.snapshotVersion, env.group, zoneId,
                        MatchCalls.OPERATION_JOIN, matchJoinPayload(userId, zoneId, at));
                if (reply.ok()) {
                    MatchJoinReply decoded = (MatchJoinReply) new MatchJoinCodec().decodeReply(reply.payload());
                    if (decoded.accepted() && decoded.position() == 0) {
                        return decoded;
                    }
                }
            } catch (RuntimeException e) {
                last = e;
            }
            Thread.sleep(200L);
        }
        throw new AssertionError("备机接管后第三人未能凑齐（position != 0）"
                + (last == null ? "" : "：" + last) + "\n备机输出：\n" + tail(env.standby.lines(), 60));
    }

    private static byte[] matchJoinPayload(long userId, int zoneId, long at) {
        return new MatchJoinCodec().encodeRequest(new Object[] {
                new MatchJoinRequest("chaos-join:" + userId, userId, zoneId, "doudizhu", 0, at)});
    }

    private static RedisNode redisNode(String name, String host, int port) {
        RedisManager.instance().init(List.of(
                new RedisNodeSpec(name, host, port, 0, 16, 16, 2_000L, false, 2_000, 2_000)));
        return RedisManager.instance().getRedisNode(name);
    }

    private static void await(String what, long timeoutMs, BooleanSupplier condition, java.util.function.Supplier<String> diag)
            throws Exception {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(300L);
        }
        throw new AssertionError("等待超时（" + timeoutMs + "ms）：" + what + "\n" + diag.get());
    }

    private static void await(String what, long timeoutMs, BooleanSupplier condition) throws Exception {
        await(what, timeoutMs, condition, () -> "");
    }

    private static String tail(List<String> lines, int count) {
        int from = Math.max(0, lines.size() - count);
        return String.join("\n", lines.subList(from, lines.size()));
    }
}
