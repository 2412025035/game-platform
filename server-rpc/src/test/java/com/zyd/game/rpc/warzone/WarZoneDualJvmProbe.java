package com.zyd.game.rpc.warzone;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.List;

import com.zyd.game.misc.warzone.PartitionPlan;
import com.zyd.game.misc.warzone.WarZoneRule;
import com.zyd.game.misc.warzone.WarZoneSnapshot;
import com.zyd.game.misc.warzone.publish.PublishMode;
import com.zyd.game.misc.warzone.publish.PublishResult;
import com.zyd.game.misc.warzone.publish.WarZonePublicationService;
import com.zyd.game.misc.warzone.sync.SyncReport;
import com.zyd.game.misc.warzone.sync.WarZoneNodeCache;
import com.zyd.game.misc.warzone.sync.WarZoneSync;
import com.zyd.game.rpc.core.RpcServer;

/**
 * <b>双 JVM 回归的四个角色</b>（由 {@link WarZoneDualJvmTest} 用 {@code ProcessBuilder} 启动）。
 *
 * <p><b>为什么要有它</b>：此前的 RPC 用例都是同进程 loopback —— 真实 socket，但同一个 JVM、
 * 同一份静态状态、同一个类加载器。这测不到「两个进程各自解析描述符」「一侧重启后另一侧怎么表现」
 * 「对端消失时是 UNAVAILABLE 还是空结果」这些只有跨进程才会出现的行为。
 *
 * <p><b>输出是一行一条的机器可读结论</b>（父进程按前缀匹配，不做模糊解析）：
 * <ul>
 *   <li>{@code READY port=N seedVersion=N seedDigest=...} —— 服务端已起并可服务；</li>
 *   <li>{@code PUBLISHED=... version=... digest=...} —— 跨进程发布的结果；</li>
 *   <li>{@code READ status=... version=... digest=...} / {@code LATEST status=... version=...} —— 跨进程读取；</li>
 *   <li>{@code PULL1=...} / {@code WAIT_KILL} / {@code PULL2=...} / {@code CACHE_STILL_ANSWERS=...} ——
 *       断线场景的两段拉取（{@code WAIT_KILL} 之后父进程杀掉服务端再发一行让子进程继续）。</li>
 * </ul>
 *
 * <p><b>并发</b>：每个角色都是单线程的一次性进程，不需要同步。
 */
public final class WarZoneDualJvmProbe {

    private static final long DEADLINE_MS = 5_000L;

    private WarZoneDualJvmProbe() {
    }

    public static void main(String[] args) throws Exception {
        String role = argument(args, "--role", "");
        int port = Integer.parseInt(argument(args, "--port", "0"));
        switch (role) {
            case "server" -> runServer(port);
            case "publish" -> runPublish(port);
            case "read" -> runRead(port, Integer.parseInt(argument(args, "--version", "1")));
            case "hold" -> runHold(port);
            default -> {
                System.out.println("USAGE --role=server|publish|read|hold --port=N [--version=N]");
                System.exit(2);
            }
        }
    }

    /** 服务端：预置一份确定的 v1，然后一直服务到被杀。 */
    private static void runServer(int port) throws Exception {
        TestWarZoneStore store = new TestWarZoneStore();
        PartitionPlan seed = currentPlan();
        PublishResult seeded = store.append(WarZoneFixtures.PURPOSE, seed, WarZoneFixtures.BASIS, -1L, 0L);
        if (!seeded.published()) {
            throw new IllegalStateException("预置 v1 失败：" + seeded.reason());
        }
        RpcServer server = RpcServer.start(port,
                new WarZoneQueryService(store).bind(),
                new WarZonePublishService(publication(store)).bind());
        System.out.println("READY port=" + server.port() + " seedVersion=" + seeded.snapshotVersion()
                + " seedDigest=" + seed.digest());
        System.out.flush();
        Thread.sleep(Long.MAX_VALUE);
    }

    /** 发布角色：从另一个进程提交一份未来版本（v2）。 */
    private static void runPublish(int port) {
        PartitionPlan future = futurePlan();
        try (WarZonePublishClient client = WarZonePublishClient.connect("127.0.0.1", port, DEADLINE_MS)) {
            PublishResult result = client.publish(future, futureStartMs(), -1L, 1L, "dual-jvm");
            System.out.println("PUBLISHED=" + result.published() + " version=" + result.snapshotVersion()
                    + " digest=" + future.digest() + " reason=" + result.reason());
        }
    }

    /** 读角色：按版本取快照，再取一次「最新」。 */
    private static void runRead(int port, int version) {
        try (WarZoneQueryClient client = WarZoneQueryClient.connect("127.0.0.1", port, DEADLINE_MS)) {
            WarZoneQueryClient.SnapshotReply byVersion = client.snapshotOfVersion(WarZoneFixtures.PURPOSE, version);
            System.out.println("READ status=" + byVersion.status() + " version="
                    + (byVersion.snapshot() == null ? 0 : byVersion.snapshot().snapshotVersion())
                    + " digest=" + (byVersion.snapshot() == null ? "" : byVersion.snapshot().digest()));
            WarZoneQueryClient.SnapshotReply latest = client.latest(WarZoneFixtures.PURPOSE);
            System.out.println("LATEST status=" + latest.status() + " version="
                    + (latest.snapshot() == null ? 0 : latest.snapshot().snapshotVersion()));
        }
    }

    /**
     * 断线角色：先拉一次（应成功），然后等父进程杀服务端，再拉一次（应是 FAILED 而不是「没发布」）。
     *
     * <p>「等父进程发一行」是为了让杀服务端与第二次拉取有确定的先后 —— 靠 sleep 会让这条用例
     * 在负载下飘（本仓库踩过两次，见交接文件坑 112）。
     */
    private static void runHold(int port) throws Exception {
        WarZoneNodeCache cache = new WarZoneNodeCache();
        try (WarZoneQueryClient client = WarZoneQueryClient.connect("127.0.0.1", port, DEADLINE_MS)) {
            WarZoneSync sync = new WarZoneSync(client.asSource(), cache);
            SyncReport first = sync.pull(WarZoneFixtures.PURPOSE, WarZoneFixtures.BASIS);
            System.out.println("PULL1=" + first.outcome() + " READY=" + first.ready()
                    + " EFFECTIVE=" + first.readiness().effectiveVersion());
            System.out.println("WAIT_KILL");
            System.out.flush();

            BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
            in.readLine();

            SyncReport second = sync.pull(WarZoneFixtures.PURPOSE, WarZoneFixtures.BASIS);
            System.out.println("PULL2=" + second.outcome() + " READY=" + second.ready()
                    + " FAILURE=" + second.failure().replace('\n', ' '));
            WarZoneSnapshot cached = null;
            try {
                cached = cache.snapshotFor(WarZoneFixtures.PURPOSE, WarZoneFixtures.BASIS);
            } catch (RuntimeException e) {
                // 记成 false 就够了，父进程断言 true
            }
            System.out.println("CACHE_STILL_ANSWERS=" + (cached != null)
                    + (cached == null ? "" : " CACHED_VERSION=" + cached.snapshotVersion()));
        }
    }

    private static WarZonePublicationService publication(TestWarZoneStore store) {
        return new WarZonePublicationService() {
            @Override
            public PartitionPlan preview(WarZoneRule rule,
                                         com.zyd.game.misc.zone.ZoneDirectorySnapshot directory, long basisMs) {
                return com.zyd.game.misc.warzone.WarZonePartitionCalculator.plan(rule, directory, basisMs);
            }

            @Override
            public PublishResult publish(String purpose, PartitionPlan plan, long effectiveFromMs,
                                         long effectiveToMs, long expectedRevision, String operator, PublishMode mode) {
                return store.append(purpose, plan, effectiveFromMs, effectiveToMs, expectedRevision, operator, mode);
            }
        };
    }

    /** v1：与 {@code WarZoneFixtures.plan(List.of(List.of(1,2), List.of(3,4)))} 同一份（跨进程可复现）。 */
    private static PartitionPlan currentPlan() {
        return WarZoneFixtures.plan(List.of(List.of(1, 2), List.of(3, 4)));
    }

    private static long futureStartMs() {
        return WarZoneFixtures.BASIS + 2 * WarZoneFixtures.DAY;
    }

    private static PartitionPlan futurePlan() {
        return WarZoneFixtures.plan("2026-11-05", List.of(List.of(1), List.of(2, 3, 4)),
                WarZoneFixtures.directory(), futureStartMs());
    }

    private static String argument(String[] args, String name, String fallback) {
        for (String arg : args) {
            if (arg.startsWith(name + "=")) {
                return arg.substring(name.length() + 1);
            }
        }
        return fallback;
    }
}
