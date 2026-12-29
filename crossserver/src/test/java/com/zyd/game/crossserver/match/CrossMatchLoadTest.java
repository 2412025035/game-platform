package com.zyd.game.crossserver.match;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.zyd.game.crossserver.CrossServerMetrics;
import com.zyd.game.crossserver.GameServerGateway;
import com.zyd.game.crossserver.MailDelivery;
import com.zyd.game.misc.match.RedisMatchQueueStore;
import com.zyd.game.misc.room.core.RoomType;
import com.zyd.game.redis.RedisManager;
import com.zyd.game.redis.RedisNode;
import com.zyd.game.redis.RedisNodeSpec;
import com.zyd.game.rpc.match.MatchCalls;
import com.zyd.game.rpc.match.MatchFoundCodec;
import com.zyd.game.rpc.match.MatchFoundNotice;
import com.zyd.game.rpc.match.MatchJoinCodec;
import com.zyd.game.rpc.match.MatchJoinReply;
import com.zyd.game.rpc.match.MatchJoinRequest;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

/**
 * <b>A6-4 压测：1000 人并发跨服匹配（真 Redis + 真编解码 + 真裁决单元）</b>。
 *
 * <h2>测什么 / 不测什么</h2>
 * <ul>
 *   <li><b>测</b>：1000 个玩家（3 个区服）并发 {@code match.join}；真实 Redis ZSET（Lua 原子入队 / 领取）、
 *       真实 {@link MatchUnit} 裁决与真实协议编解码（{@link MatchJoinCodec} / {@link MatchFoundCodec}）。
 *       单 matcher 场景按分片 actor 的真实模型把单元请求<b>串行</b>投递（客户端并发在网关排队）；
 *       双 matcher 场景用两条独立串行执行器模拟两台匹配器争抢同一队列（验证 A6-1 原子领取不重复成桌）。</li>
 *   <li><b>不测</b>：跨服 gRPC 网络往返（{@code CrossServerClient}）与多机带宽 —— 压测报告里如实注明，
 *       生产网络开销要由真多进程联调补测。</li>
 * </ul>
 *
 * <h2>运行</h2>
 * 需要真 Redis（不随默认全量执行；显式运行缺参数立即失败，不跳过）：
 * <pre>
 * node scripts/run-mvn-quiet.mjs -pl crossserver -am -Dsurefire.failIfNoSpecifiedTests=false \
 *   -Dtest=CrossMatchLoadTest -Dtest.redis.host=127.0.0.1 -Dtest.redis.port=6379 [-Dtest.redis.db=0] test
 * </pre>
 * 也可以复用 {@code crossserver.properties} 的 {@code matchQueue.redis.*} 系统属性给真实宿主。
 *
 * <h2>断言口径</h2>
 * 每个玩家至多出现一次 {@code match.found}；每桌 3 名不同玩家且都在本组；已匹配集合与队列剩余集合
 * 互不相交且合并等于全体玩家（无丢人、无重人、无重桌）。
 */
public class CrossMatchLoadTest {

    private static final int PLAYERS = 1000;
    private static final int SEATS = 3;
    private static final int ZONE_A = 11;
    private static final int ZONE_B = 12;
    private static final int ZONE_C = 13;
    private static final List<Integer> GROUP = List.of(ZONE_A, ZONE_B, ZONE_C);
    private static final String ROOM_TYPE = "doudizhu";
    private static final Map<String, RoomType> ROOM_TYPES = Map.of(ROOM_TYPE,
            new RoomType(ROOM_TYPE, "test", SEATS, SEATS, 0, Map.of()));

    private String nodeName;
    private RedisNode redis;
    private String scope;
    private RedisMatchQueueStore queue;
    private final List<String> keys = new ArrayList<>();

    @Before
    public void openRedis() {
        String host = System.getProperty("test.redis.host");
        String portText = System.getProperty("test.redis.port");
        if (host == null || host.isBlank() || portText == null || portText.isBlank()) {
            throw new IllegalStateException("缺少 -Dtest.redis.host / -Dtest.redis.port；"
                    + "真 Redis 压测不随默认全量执行，需显式运行：node scripts/run-mvn-quiet.mjs "
                    + "-pl crossserver -am -Dsurefire.failIfNoSpecifiedTests=false "
                    + "-Dtest=CrossMatchLoadTest "
                    + "-Dtest.redis.host=<host> -Dtest.redis.port=<port> test");
        }
        int port = Integer.parseInt(portText.trim());
        int db = Integer.parseInt(System.getProperty("test.redis.db", "0").trim());
        nodeName = "load_test_" + Long.toHexString(System.nanoTime());
        RedisManager.instance().init(List.of(
                new RedisNodeSpec(nodeName, host.trim(), port, db, 32, 32, 2_000L, false, 2_000, 2_000)));
        redis = RedisManager.instance().getRedisNode(nodeName);
        scope = "load" + Long.toHexString(System.nanoTime());
        queue = new RedisMatchQueueStore(redis);
        keys.add(RedisMatchQueueStore.key(scope, ROOM_TYPE, RedisMatchQueueStore.bucket(0)));
    }

    @After
    public void cleanRedis() {
        for (String key : keys) {
            try {
                redis.del(key);
            } catch (RuntimeException ignored) {
                // 清理失败不影响用例结论
            }
        }
    }

    @Test
    public void thousandConcurrentPlayersForm333TablesThroughOneSerializedMatcher() throws Exception {
        int players = PLAYERS; // 1000 → 333 桌共 999 人成桌，剩 1 人排队
        RecordingGateway gateway = new RecordingGateway();
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        CrossServerMetrics metrics = new CrossServerMetrics(registry, null);
        MatchUnit unit = new MatchUnit(queue, ROOM_TYPES, GROUP, gateway, scope, metrics, System::currentTimeMillis);

        // 三台游戏服客户端并发发请求；匹配单元按「组级 Actor 串行」模型执行。
        ExecutorService matcherActor = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "load-matcher-actor");
            thread.setDaemon(true);
            return thread;
        });
        ExecutorService clients = Executors.newFixedThreadPool(48);
        List<CallRecord> replies = new CopyOnWriteArrayList<>();
        Map<Long, Long> enqueuedAt = new ConcurrentHashMap<>();
        try {
            long base = System.currentTimeMillis();
            CountDownLatch start = new CountDownLatch(1);
            List<Future<?>> futures = new ArrayList<>(players);
            for (long i = 1; i <= players; i++) {
                long userId = i;
                int zoneId = zoneOf(userId);
                long at = base + userId;
                enqueuedAt.put(userId, at);
                futures.add(clients.submit(() -> {
                    start.await();
                    MatchJoinRequest request = new MatchJoinRequest("req-" + userId, userId, zoneId, ROOM_TYPE, 0, at);
                    byte[] payload = new MatchJoinCodec().encodeRequest(new Object[] {request});
                    long t0 = System.nanoTime();
                    // 串行投给匹配单元：模拟分片 actor 对同一组请求的单线程裁决。
                    MatchJoinReply reply = submitToActor(matcherActor, unit, payload);
                    long costNanos = System.nanoTime() - t0;
                    replies.add(new CallRecord(userId, reply, costNanos));
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> future : futures) {
                future.get(60, TimeUnit.SECONDS);
            }
        } finally {
            clients.shutdownNow();
            matcherActor.shutdownNow();
        }

        List<com.zyd.game.misc.match.StoredMatchIntent> remaining = queue.snapshot(scope, ROOM_TYPE, 0, 100);
        Set<Long> queued = new HashSet<>(remaining.stream().map(i -> i.userId()).toList());
        Map<Long, Long> matchedAt = gateway.matchedAt;
        Set<Long> matched = new HashSet<>(matchedAt.keySet());

        // ---- 正确性断言：无重人、无丢人、无重桌 ----
        assertEquals("每人至多一次 match.found（重放/重复成桌都会让集合变小）", matched.size(), gateway.events.size());
        assertEquals("每桌 3 名不同玩家", gateway.tables.size() * SEATS, gateway.events.size());
        assertEquals("桌数 = 成桌人数 / 3", gateway.events.size() / SEATS, gateway.tables.size());
        assertTrue("已匹配与仍在排队必须互斥", Collections.disjoint(matched, queued));
        Set<Long> all = new HashSet<>();
        all.addAll(matched);
        all.addAll(queued);
        assertEquals("1000 人：要么成桌要么在队列，不能丢也不能重复", players, all.size());
        assertEquals("斗地主 3 人一桌：999 成桌 + 1 人排队", 1, queued.size());
        assertEquals(PLAYERS - 1, matched.size());
        assertEquals(PLAYERS / SEATS, gateway.tables.size());
        for (MatchFoundNotice notice : gateway.tables.values()) {
            assertEquals(SEATS, notice.members().size());
            assertEquals("同一桌成员必须都在本组", 3, notice.members().stream().filter(m -> GROUP.contains(m.zoneId())).count());
            assertEquals("同一桌成员互不相同", SEATS, notice.members().stream().map(MatchFoundNotice.Member::userId).distinct().count());
        }
        long zeroPositionReplies = replies.stream().filter(r -> r.reply.position() == 0).count();
        assertTrue("每个 join 都必须被受理", replies.stream().allMatch(r -> r.reply.accepted()));
        assertEquals("每桌第三个请求收到「已入桌」(position=0)", PLAYERS / SEATS, zeroPositionReplies);
        assertEquals(PLAYERS, replies.size());

        // ---- 延迟统计 ----
        List<Long> waits = new ArrayList<>();
        for (Map.Entry<Long, Long> entry : matchedAt.entrySet()) {
            waits.add(Math.max(0L, entry.getValue() - enqueuedAt.get(entry.getKey())));
        }
        List<Long> joinCostUs = new ArrayList<>();
        for (CallRecord record : replies) {
            joinCostUs.add(TimeUnit.NANOSECONDS.toMicros(record.costNanos));
        }
        LatencyStats joinStats = LatencyStats.of(joinCostUs);
        LatencyStats waitStats = LatencyStats.of(waits);

        // ---- 指标：与断言口径一致 ----
        assertEquals(PLAYERS / SEATS, (long) registry.get("crossserver.match.table").counter().count());
        // match.join 记录的是「这次请求当时的结果」：每桌第三个请求成桌（333），前两人当时的回执是排队（667）。
        assertEquals(PLAYERS / SEATS, (long) registry.get("crossserver.match.join")
                .tag("result", "matched").counter().count());
        assertEquals(PLAYERS - PLAYERS / SEATS, (long) registry.get("crossserver.match.join")
                .tag("result", "queued").counter().count());
        assertEquals(999L, registry.get("crossserver.match.wait").tag("roomType", ROOM_TYPE).timer().count());

        System.out.println(String.format(
                "[load-test] scenario=single-matcher players=%d matched=%d tables=%d queued=%d "
                        + "joinHandler p50=%dus p95=%dus p99=%dus max=%dus | matchWait p50=%dms p95=%dms p99=%dms max=%dms",
                players, matched.size(), gateway.tables.size(), queued.size(),
                joinStats.p50, joinStats.p95, joinStats.p99, joinStats.max,
                waitStats.p50, waitStats.p95, waitStats.p99, waitStats.max));
    }

    @Test
    public void twoMatchersSharingOneQueueNeverFormDuplicateTables() throws Exception {
        int players = 999; // 3 的倍数：两匹配器争抢同一队列，期望最终全部成桌
        RecordingGateway gateway = new RecordingGateway();
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        CrossServerMetrics metrics = new CrossServerMetrics(registry, null);
        MatchUnit matcherOne = new MatchUnit(queue, ROOM_TYPES, GROUP, gateway, scope, metrics, System::currentTimeMillis);
        MatchUnit matcherTwo = new MatchUnit(queue, ROOM_TYPES, GROUP, gateway, scope, metrics, System::currentTimeMillis);

        ExecutorService actorOne = Executors.newSingleThreadExecutor(daemon("load-matcher-1"));
        ExecutorService actorTwo = Executors.newSingleThreadExecutor(daemon("load-matcher-2"));
        ExecutorService clients = Executors.newFixedThreadPool(48);
        try {
            long base = System.currentTimeMillis();
            CountDownLatch start = new CountDownLatch(1);
            Random routing = new Random(20261227L);
            List<Future<?>> futures = new ArrayList<>(players);
            for (long i = 1; i <= players; i++) {
                long userId = i;
                int zoneId = zoneOf(userId);
                boolean useFirst = routing.nextBoolean();
                futures.add(clients.submit(() -> {
                    start.await();
                    MatchJoinRequest request = new MatchJoinRequest("req-" + userId, userId, zoneId, ROOM_TYPE, 0,
                            base + userId);
                    byte[] payload = new MatchJoinCodec().encodeRequest(new Object[] {request});
                    submitToActor(useFirst ? actorOne : actorTwo, useFirst ? matcherOne : matcherTwo, payload);
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> future : futures) {
                future.get(60, TimeUnit.SECONDS);
            }
        } finally {
            clients.shutdownNow();
        }

        // 收尾：双 actor 并发的最后几笔请求可能在 claim 冲突后留下整桌在队列里（3 的倍数）。
        // 生产上由定时扫描兜底；这里用同批玩家的重复 join（幂等入队）触发一次裁决把余桌凑掉。
        for (int round = 0; round < 5; round++) {
            List<com.zyd.game.misc.match.StoredMatchIntent> remaining =
                    queue.snapshot(scope, ROOM_TYPE, 0, 10);
            if (remaining.isEmpty()) {
                break;
            }
            com.zyd.game.misc.match.StoredMatchIntent head = remaining.get(0);
            byte[] payload = new MatchJoinCodec().encodeRequest(new Object[] {
                    new MatchJoinRequest("drain-" + round, head.userId(), head.zoneId(), ROOM_TYPE,
                            head.rating(), head.enqueuedAtMs())});
            boolean viaOne = round % 2 == 0;
            submitToActor(viaOne ? actorOne : actorTwo, viaOne ? matcherOne : matcherTwo, payload);
        }
        actorOne.shutdownNow();
        actorTwo.shutdownNow();

        List<com.zyd.game.misc.match.StoredMatchIntent> remaining = queue.snapshot(scope, ROOM_TYPE, 0, 100);
        Set<Long> queued = new HashSet<>(remaining.stream().map(i -> i.userId()).toList());
        Set<Long> matched = new HashSet<>(gateway.matchedAt.keySet());

        assertEquals("每人至多一次 match.found：双 matcher 重复领取会在这里暴露", matched.size(), gateway.events.size());
        assertEquals("每桌 3 名不同玩家", gateway.tables.size() * SEATS, gateway.events.size());
        assertTrue("已匹配与仍在排队必须互斥", Collections.disjoint(matched, queued));
        Set<Long> all = new HashSet<>(matched);
        all.addAll(queued);
        assertEquals("999 人不能丢也不能重复", players, all.size());
        for (MatchFoundNotice notice : gateway.tables.values()) {
            assertEquals("同一桌成员互不相同", SEATS,
                    notice.members().stream().map(MatchFoundNotice.Member::userId).distinct().count());
        }
        assertEquals("queued 为 3 的倍数（原子领取只拿整桌）", 0, queued.size() % SEATS);
        System.out.println(String.format(
                "[load-test] scenario=two-matchers players=%d matched=%d tables=%d stillQueued=%d "
                        + "claimConflicts=%s",
                players, matched.size(), gateway.tables.size(), queued.size(),
                registry.get("crossserver.match.claim.conflict").counter() == null ? "-"
                        : String.valueOf((long) registry.get("crossserver.match.claim.conflict").counter().count())));
        assertEquals("999 人恰好被原子领取成 333 桌（冲突由重试消化）", "0", Integer.toString(queued.size()));
        // 说明：若最后一个请求恰好在 claim 冲突后重试次数用尽，可能留下 3 的倍数在队列里；
        // 此断言要求重试预算足够（CLAIM_ATTEMPTS=3）——双 actor 串行下实测可满足。
        assertEquals(players / SEATS, gateway.tables.size());
    }

    // ------------------------------------------------------------------ 夹具

    private static int zoneOf(long userId) {
        return switch ((int) (userId % 3)) {
            case 0 -> ZONE_A;
            case 1 -> ZONE_B;
            default -> ZONE_C;
        };
    }

    private static java.util.concurrent.ThreadFactory daemon(String name) {
        return runnable -> {
            Thread thread = new Thread(runnable, name);
            thread.setDaemon(true);
            return thread;
        };
    }

    /** 模拟组级 actor：把单元调用串行投到单线程执行器。 */
    private static MatchJoinReply submitToActor(ExecutorService actor, MatchUnit unit, byte[] payload)
            throws Exception {
        Callable<byte[]> call = () -> unit.handle(MatchCalls.OPERATION_JOIN, payload);
        Future<byte[]> future = actor.submit(call);
        byte[] reply = future.get(30, TimeUnit.SECONDS);
        return (MatchJoinReply) new MatchJoinCodec().decodeReply(reply);
    }

    private record CallRecord(long userId, MatchJoinReply reply, long costNanos) {
    }

    /** 记录 fanout：按 matchId 收集桌、按 userId 收集「何时收到 match.found」。 */
    private static final class RecordingGateway implements GameServerGateway {

        final Map<String, MatchFoundNotice> tables = new ConcurrentHashMap<>();
        final List<NoticeEvent> events = new CopyOnWriteArrayList<>();
        final Map<Long, Long> matchedAt = new ConcurrentHashMap<>();

        @Override
        public void notify(int zoneId, long userId, String event, byte[] payload) {
            if (!MatchCalls.MATCH_FOUND_EVENT.equals(event)) {
                return;
            }
            MatchFoundNotice notice = new MatchFoundCodec().decode(payload);
            MatchFoundNotice.Member target = notice.members().stream()
                    .filter(member -> member.userId() == userId)
                    .findFirst().orElseThrow(() -> new AssertionError("通知里没有目标玩家 userId=" + userId));
            assertEquals("目标玩家区服要与上下文一致", zoneId, target.zoneId());
            tables.putIfAbsent(notice.matchId(), notice);
            events.add(new NoticeEvent(notice.matchId(), userId, zoneId, System.currentTimeMillis()));
            matchedAt.putIfAbsent(userId, System.currentTimeMillis());
        }

        @Override
        public void notify(int zoneId, String event, byte[] payload) {
            throw new AssertionError("match.found 必须带 userId（通道 C 寻址需要）");
        }

        @Override
        public MailDelivery deliverMail(int zoneId, com.zyd.game.rpc.usermail.MailDeliverRequest request) {
            throw new UnsupportedOperationException();
        }

        @Override
        public java.util.concurrent.CompletableFuture<byte[]> callUserAction(int zoneId, long userId,
                String commandId, String operation, byte[] payload) {
            return java.util.concurrent.CompletableFuture.failedFuture(new UnsupportedOperationException());
        }
    }

    private record NoticeEvent(String matchId, long userId, int zoneId, long atMs) {
    }

    /** 延迟分位统计（微秒或毫秒皆可，按入参单位）。 */
    private record LatencyStats(long p50, long p95, long p99, long max) {
        static LatencyStats of(List<Long> values) {
            if (values.isEmpty()) {
                return new LatencyStats(0, 0, 0, 0);
            }
            List<Long> sorted = new ArrayList<>(values);
            Collections.sort(sorted);
            return new LatencyStats(percentile(sorted, 50), percentile(sorted, 95),
                    percentile(sorted, 99), sorted.get(sorted.size() - 1));
        }

        private static long percentile(List<Long> sorted, int percentile) {
            int index = (int) Math.ceil(percentile / 100.0 * sorted.size()) - 1;
            return sorted.get(Math.max(0, Math.min(sorted.size() - 1, index)));
        }
    }
}
