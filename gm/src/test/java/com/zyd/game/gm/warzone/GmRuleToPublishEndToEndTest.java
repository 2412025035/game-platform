package com.zyd.game.gm.warzone;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.locks.ReentrantLock;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.zyd.game.base.util.LogLevel;
import com.zyd.game.base.util.LogSink;
import com.zyd.game.misc.warzone.PartitionPlan;
import com.zyd.game.misc.warzone.WarZoneDiff;
import com.zyd.game.misc.warzone.WarZoneNotPublishedException;
import com.zyd.game.misc.warzone.WarZonePartitionCalculator;
import com.zyd.game.misc.warzone.WarZoneQuery;
import com.zyd.game.misc.warzone.WarZoneRef;
import com.zyd.game.misc.warzone.publish.WarZoneRepository;
import com.zyd.game.misc.warzone.WarZoneRule;
import com.zyd.game.misc.warzone.WarZoneSnapshot;
import com.zyd.game.misc.warzone.placement.AutoPlacementStrategy;
import com.zyd.game.misc.warzone.placement.CrossNodeInfo;
import com.zyd.game.misc.warzone.placement.CrossNodeRole;
import com.zyd.game.misc.warzone.placement.CrossNodeStatus;
import com.zyd.game.misc.warzone.placement.GroupPlacement;
import com.zyd.game.misc.warzone.placement.LeaseGrant;
import com.zyd.game.misc.warzone.placement.LeaseState;
import com.zyd.game.misc.warzone.placement.NodeDirectory;
import com.zyd.game.misc.warzone.placement.PlacementPlan;
import com.zyd.game.misc.warzone.placement.PlacementPolicy;
import com.zyd.game.misc.warzone.placement.PlacementPublishResult;
import com.zyd.game.misc.warzone.placement.PlacementQuery;
import com.zyd.game.misc.warzone.placement.PlacementRepository;
import com.zyd.game.misc.warzone.placement.PlacementSnapshot;
import com.zyd.game.misc.warzone.placement.ShardKey;
import com.zyd.game.misc.warzone.placement.ShardLease;
import com.zyd.game.misc.warzone.publish.EffectiveWindows;
import com.zyd.game.misc.warzone.publish.PublishMode;
import com.zyd.game.misc.warzone.publish.PublishResult;
import com.zyd.game.misc.warzone.publish.WarZonePublicationService;
import com.zyd.game.misc.zone.ZoneDefinition;
import com.zyd.game.misc.zone.ZoneDirectorySnapshot;
import com.zyd.game.misc.zone.ZoneStatus;
import com.zyd.game.misc.zone.ZoneUnitDefinition;
import com.zyd.game.rpc.core.RpcServer;
import com.zyd.game.rpc.warzone.PlacementControlClient;
import com.zyd.game.rpc.warzone.PlacementControlService;
import com.zyd.game.rpc.warzone.PlacementQueryClient;
import com.zyd.game.rpc.warzone.PlacementQueryService;
import com.zyd.game.rpc.warzone.WarZonePublishClient;
import com.zyd.game.rpc.warzone.WarZonePublishService;
import com.zyd.game.rpc.warzone.WarZoneQueryClient;
import com.zyd.game.rpc.warzone.WarZoneQueryService;
import com.zyd.game.rpc.warzone.consumer.WarZoneGmRole;
import com.zyd.game.rpc.warzone.publish.LeaseManager;
import com.zyd.game.rpc.warzone.publish.PlacementPublisher;
import com.zyd.game.rpc.warzone.store.CrossNodeStore;
import com.zyd.game.rpc.warzone.store.PlacementPolicyStore;
import com.zyd.game.rpc.warzone.store.ShardLeaseStore;

/**
 * P4 第 4 条端到端验收：<b>规则生成 → 局部微调 → 预览差异与承载落点 → 发布生效</b>。
 *
 * <p><b>为什么必须真起控制面</b>：这条链路的价值全在「四段串起来之后口径仍然一致」——
 * 预览差异用的是分区计算器的口径、发布记录里的差异是同一份、承载落点用的是承载计算器、
 * 而看板读回来的是服务端重算后的摘要。任何一段换成替身，就只剩「自己和自己对得上」。
 * 所以这里起真实 gRPC 服务（真端口 + 真客户端），只把<b>存储</b>换成内存实现。
 *
 * <p><b>为什么要先微调再预览</b>：任务书要求「局部微调一个服」之后差异必须只报这一处变化。
 * 如果差异是按「整份重新比」算的，微调一行会显示出成百上千条变化 —— 那是算法口径错了，
 * 而不是操作错了。
 *
 * <p><b>时间全部显式</b>：生效起点用 {@code BASIS + 2*DAY} 而不是「现在」，
 * 这样「微调后的归属什么时候生效」可以被断言，而不依赖用例运行时刻。
 */
class GmRuleToPublishEndToEndTest {

    private static final String PURPOSE = "activity_a";

    private static final String PERIOD = "2026-W50";

    private static final long BASIS_MS = 1_000L * 86_400_000L;

    private static final long DAY_MS = 86_400_000L;

    private static final long DEADLINE_MS = 5_000L;

    private static final long LEASE_TTL_MS = 30_000L;

    private static final String NODE_POOL = "default";

    private static final String OPERATOR = "gm:alice#T-2048";

    private InMemoryWarZoneStore warZones;

    private InMemoryNodeStore nodes;

    private InMemoryLeaseStore leases;

    private InMemoryPolicyStore policies;

    private InMemoryPlacementStore placements;

    private PlacementPublisher publisher;

    private RpcServer server;

    private WarZoneQueryClient warZoneQuery;

    private WarZonePublishClient warZonePublish;

    private PlacementQueryClient placementQuery;

    private PlacementControlClient placementControl;

    private WarZoneGmRole gmRole;

    private GmWarZoneService gmService;

    private PeerWarZoneControl peerControl;

    private RecordingSink sink;

    @BeforeEach
    void startControlPlane() {
        warZones = new InMemoryWarZoneStore();
        nodes = new InMemoryNodeStore();
        leases = new InMemoryLeaseStore();
        policies = new InMemoryPolicyStore(policy());
        placements = new InMemoryPlacementStore(warZones, nodes, leases);
        publisher = new PlacementPublisher(placements, placements, policies, nodes, leases, LEASE_TTL_MS);
        LeaseManager leaseManager = new LeaseManager(leases, policies, nodes, LEASE_TTL_MS);

        WarZonePublicationService publication = new WarZonePublicationService() {
            @Override
            public PartitionPlan preview(WarZoneRule rule, ZoneDirectorySnapshot directory, long basisMs) {
                return WarZonePartitionCalculator.plan(rule, directory, basisMs);
            }

            @Override
            public PublishResult publish(String purpose, PartitionPlan plan, long effectiveFromMs,
                                         long effectiveToMs, long expectedRevision, String operator,
                                         PublishMode mode) {
                return warZones.append(purpose, plan, effectiveFromMs, effectiveToMs, expectedRevision,
                        operator, mode);
            }
        };

        server = RpcServer.start(0,
                new WarZoneQueryService(warZones).bind(),
                new WarZonePublishService(publication).bind(),
                new PlacementQueryService(placements, warZones).bind(),
                new PlacementControlService(placements, publisher, leaseManager, nodes,
                        () -> BASIS_MS + DAY_MS).bind());

        String host = "127.0.0.1";
        int port = server.port();
        warZoneQuery = WarZoneQueryClient.connect(host, port, DEADLINE_MS);
        warZonePublish = WarZonePublishClient.connect(host, port, DEADLINE_MS);
        placementQuery = PlacementQueryClient.connect(host, port, DEADLINE_MS);
        placementControl = PlacementControlClient.connect(host, port, DEADLINE_MS);

        sink = new RecordingSink();
        gmRole = new WarZoneGmRole(warZoneQuery, warZonePublish, PURPOSE, sink);
        peerControl = new PeerWarZoneControl(host, port, DEADLINE_MS);
        gmService = new GmWarZoneService(peerControl, 10);
    }

    @AfterEach
    void stopControlPlane() {
        if (peerControl != null) {
            peerControl.close();
            peerControl = null;
        }
        gmService = null;
        if (placementControl != null) {
            placementControl.close();
        }
        if (placementQuery != null) {
            placementQuery.close();
        }
        if (warZonePublish != null) {
            warZonePublish.close();
        }
        if (warZoneQuery != null) {
            warZoneQuery.close();
        }
        if (server != null) {
            server.close();
            server = null;
        }
    }
    // ------------------------------------------------------------------ 主链路

    @Test
    void ruleShouldBeTweakedPreviewedAndTakeEffect() {
        registerNodes();

        ZoneDirectorySnapshot directory = directory(6);
        PartitionPlan first = plan(List.of(List.of(1, 2), List.of(3, 4), List.of(5, 6)), 1L, directory);
        WarZoneGmRole.ManualPublish publishedV1 = gmRole.publishManual(OPERATOR, first, BASIS_MS, -1L, 0L,
                false);
        assertTrue(publishedV1.result().published(), "首次发布必须成功：" + publishedV1.result().reason());
        assertEquals(1L, publishedV1.result().snapshotVersion());
        assertEquals(6, publishedV1.diff().addedZones().size(), "从未发布过时整份划分都算新增，不能显示「无变化」");

        PartitionPlan tweaked = plan(List.of(List.of(1, 2), List.of(3, 4, 5), List.of(6)), 2L, directory);
        WarZoneDiff preview = gmRole.previewDiff(tweaked);
        assertTrue(preview.addedZones().isEmpty(), "局部微调不新增任何服：" + preview.addedZones());
        assertTrue(preview.removedZones().isEmpty(), "局部微调不移除任何服：" + preview.removedZones());
        assertEquals(1, preview.moves().size(), "微调一个服只能报一处换组");
        WarZoneDiff.ZoneMove move = preview.moves().get(0);
        assertEquals(5, move.zoneId());
        assertEquals(2, move.from().groupIndex());
        assertEquals(1, move.to().groupIndex());

        long startV2 = BASIS_MS + 2 * DAY_MS;
        WarZoneGmRole.ManualPublish publishedV2 = gmRole.publishManual(OPERATOR, tweaked, startV2, -1L, 1L,
                false);
        assertTrue(publishedV2.result().published(), "微调后的发布必须成功：" + publishedV2.result().reason());
        assertEquals(2L, publishedV2.result().snapshotVersion());
        assertEquals(1, publishedV2.diff().moves().size(), "发布记录里的差异必须与预览一致（同一算法只算一次）");
        assertTrue(sink.hasEvent(WarZoneGmRole.EVENT_PUBLISH), "每次人工发布都要留审计日志");

        List<GmWarZoneViews.WarZoneVersion> versions = gmService.versions(PURPOSE);
        assertEquals(2, versions.size());
        GmWarZoneViews.WarZoneVersion latest = versions.get(versions.size() - 1);
        assertEquals(2L, latest.snapshotVersion());
        assertEquals(List.of(1, 2), latest.groups().get(0).zoneIds());
        assertEquals(List.of(3, 4, 5), latest.groups().get(1).zoneIds());
        assertEquals(List.of(6), latest.groups().get(2).zoneIds());

        WarZoneSnapshot snapshotV2 = warZoneQuery.snapshotAt(PURPOSE, startV2).snapshot();
        assertNotNull(snapshotV2);
        assertEquals(1, snapshotV2.warZoneOf(5).groupIndex(), "微调后的归属必须按生效起点切换");
        assertEquals(2, warZoneQuery.snapshotAt(PURPOSE, BASIS_MS + DAY_MS).snapshot().warZoneOf(5).groupIndex(), "生效起点之前仍是上一期的归属");

        PlacementPlan previewPlan = publisher.preview(snapshotV2);
        assertEquals(3, previewPlan.placements().size(), "每个逻辑战区各一份归属");
        Set<String> owners = new TreeSet<>();
        for (GroupPlacement placement : previewPlan.placements()) {
            owners.add(placement.ownerNodeId());
            assertEquals(1L, placement.ownerEpoch(), "首次承载的代次必须是 1");
        }
        assertEquals(Set.of("cross-1", "cross-2"), owners, "3 个组超过单节点上限，两台节点都要用上");

        List<GmWarZoneRequests.PublishPlacement.PlacementGroup> groups = new ArrayList<>();
        for (GroupPlacement placement : previewPlan.placements()) {
            groups.add(new GmWarZoneRequests.PublishPlacement.PlacementGroup(placement.groupIndex(),
                    placement.ownerNodeId(), placement.ownerEpoch()));
        }
        GmWarZoneViews.PublishOutcome outcome = gmService.publish(PURPOSE,
                new GmWarZoneRequests.PublishPlacement(2L, 1L, 0L, false, "按预览落点发布", groups), OPERATOR);
        assertTrue(outcome.published(), "承载发布必须成功：" + outcome.reason());
        assertEquals(1L, outcome.placementVersion());

        GmWarZoneViews.PlacementBoard board = gmService.board(PURPOSE, 2L).orElseThrow();
        assertEquals(2L, board.snapshotVersion());
        assertEquals(1L, board.placementVersion());
        assertEquals(1L, board.policyVersion());
        assertEquals(3, board.groups().size());
        assertEquals(2, board.nodes().size(), "看板必须能看到两台承载节点");
        assertEquals(3, board.leases().size(), "发布承载方案后租约必须对齐（方案是意图、租约是事实）");
        for (GmWarZoneViews.PlacementGroup group : board.groups()) {
            GmWarZoneViews.Lease lease = leaseOf(board, group.groupIndex());
            assertNotNull(lease, "第 " + group.groupIndex() + " 组没有租约");
            assertEquals(group.ownerNodeId(), lease.ownerNodeId());
            assertEquals(group.ownerEpoch(), lease.ownerEpoch());
            assertEquals(LeaseState.ACTIVE.name(), lease.state());
        }
        assertEquals(3, leases.aligned.size());
    }

    // ------------------------------------------------------------------ 幂等

    @Test
    void replayedPublishShouldHitIdempotencyWithoutCreatingASecondVersion() {
        registerNodes();

        PartitionPlan plan = plan(List.of(List.of(1, 2), List.of(3, 4), List.of(5, 6)), 1L, directory(6));
        WarZoneGmRole.ManualPublish first = gmRole.publishManual(OPERATOR, plan, BASIS_MS, -1L, 0L, false);
        assertTrue(first.result().published());
        long revision = gmRole.currentRevision();
        assertEquals(1L, revision);

        WarZoneGmRole.ManualPublish replay = gmRole.publishManual(OPERATOR, plan, BASIS_MS, -1L, 0L, false);
        assertFalse(replay.result().published(), "重放不能算作一次新的发布");
        assertEquals(1L, replay.result().snapshotVersion(), "重放必须回到已分配的同一个版本号");
        assertEquals(revision, replay.result().revision());
        assertEquals(1, gmService.versions(PURPOSE).size(), "重放绝不能产生第二个版本");
    }

    // ------------------------------------------------------------------ 乐观锁

    @Test
    void staleRevisionShouldConflictAndKeepThePublishedVersion() {
        registerNodes();

        ZoneDirectorySnapshot directory = directory(6);
        PartitionPlan first = plan(List.of(List.of(1, 2), List.of(3, 4), List.of(5, 6)), 1L, directory);
        assertTrue(gmRole.publishManual(OPERATOR, first, BASIS_MS, -1L, 0L, false).result().published());

        PartitionPlan tweaked = plan(List.of(List.of(1, 2), List.of(3, 4, 5), List.of(6)), 2L, directory);
        WarZoneGmRole.ManualPublish stale = gmRole.publishManual(OPERATOR, tweaked, BASIS_MS + 2 * DAY_MS, -1L,
                0L, false);
        assertFalse(stale.result().published(), "旧修订号必须冲突而不是覆盖");
        assertEquals(1L, stale.result().revision(), "冲突结果必须带回当前修订号，供页面重读后重提");
        assertEquals(1, gmService.versions(PURPOSE).size(), "冲突不写入：版本数不变");

        WarZoneGmRole.ManualPublish retried = gmRole.publishManual(OPERATOR, tweaked, BASIS_MS + 2 * DAY_MS,
                -1L, gmRole.currentRevision(), false);
        assertTrue(retried.result().published(), "读到新修订号后重提必须成功：" + retried.result().reason());
        assertEquals(2L, retried.result().snapshotVersion());
    }
    // ------------------------------------------------------------------ 夹具

    private void registerNodes() {
        CrossNodeInfo cross1 = placementControl.register(node("cross-1", 9101));
        CrossNodeInfo cross2 = placementControl.register(node("cross-2", 9102));
        assertEquals("cross-1", cross1.nodeId());
        assertEquals("cross-2", cross2.nodeId());
    }

    private static CrossNodeInfo node(String nodeId, int port) {
        return new CrossNodeInfo(nodeId, CrossNodeRole.PRIMARY, CrossNodeStatus.UP, Set.of(NODE_POOL),
                Set.of(PURPOSE), 1, "10.0.0.1", port, 1L);
    }

    private static PlacementPolicy policy() {
        return new PlacementPolicy(PURPOSE, 1L, NODE_POOL, NODE_POOL, AutoPlacementStrategy.CONTIGUOUS_PACK,
                5, 0, false, List.of());
    }

    private static PartitionPlan plan(List<List<Integer>> groups, long ruleVersion,
                                      ZoneDirectorySnapshot directory) {
        WarZoneRule rule = new WarZoneRule.ExplicitList(PURPOSE, PERIOD, ruleVersion, groups);
        return WarZonePartitionCalculator.plan(rule, directory, BASIS_MS + 10 * DAY_MS);
    }

    private static ZoneDirectorySnapshot directory(int zoneCount) {
        List<ZoneDefinition> zones = new ArrayList<>(zoneCount);
        List<ZoneUnitDefinition> resources = new ArrayList<>(zoneCount);
        for (int zoneId = 1; zoneId <= zoneCount; zoneId++) {
            zones.add(new ZoneDefinition(zoneId, "zone-" + zoneId, BASIS_MS, ZoneStatus.OPEN, zoneId, null));
            resources.add(new ZoneUnitDefinition(zoneId, List.of(zoneId)));
        }
        return new ZoneDirectorySnapshot(1L, BASIS_MS, zones, resources);
    }

    private static GmWarZoneViews.Lease leaseOf(GmWarZoneViews.PlacementBoard board, int groupIndex) {
        for (GmWarZoneViews.Lease lease : board.leases()) {
            if (lease.groupIndex() == groupIndex) {
                return lease;
            }
        }
        return null;
    }

    /** 战区存储的内存实现：先判幂等、再判乐观锁（顺序是契约的一部分）。 */
    static final class InMemoryWarZoneStore implements WarZoneRepository, WarZoneQuery {

        private final ReentrantLock lock = new ReentrantLock();

        private final Map<String, List<WarZoneSnapshot>> versions = new HashMap<>();

        private final Map<String, Long> revisions = new HashMap<>();

        @Override
        public Optional<WarZoneSnapshot> latest(String purpose) {
            lock.lock();
            try {
                List<WarZoneSnapshot> list = versions.get(purpose);
                return list == null || list.isEmpty()
                        ? Optional.empty() : Optional.of(list.get(list.size() - 1));
            } finally {
                lock.unlock();
            }
        }

        @Override
        public Optional<WarZoneSnapshot> snapshot(String purpose, long snapshotVersion) {
            lock.lock();
            try {
                List<WarZoneSnapshot> list = versions.get(purpose);
                if (list != null) {
                    for (WarZoneSnapshot snapshot : list) {
                        if (snapshot.snapshotVersion() == snapshotVersion) {
                            return Optional.of(snapshot);
                        }
                    }
                }
                return Optional.empty();
            } finally {
                lock.unlock();
            }
        }

        @Override
        public List<WarZoneSnapshot> history(String purpose, long fromMs, long toMs) {
            lock.lock();
            try {
                List<WarZoneSnapshot> list = versions.get(purpose);
                if (list == null) {
                    return List.of();
                }
                List<WarZoneSnapshot> matched = new ArrayList<>();
                for (WarZoneSnapshot snapshot : list) {
                    long end = snapshot.effectiveToMs() == -1 ? Long.MAX_VALUE : snapshot.effectiveToMs();
                    if (snapshot.effectiveFromMs() < toMs && end > fromMs) {
                        matched.add(snapshot);
                    }
                }
                return Collections.unmodifiableList(matched);
            } finally {
                lock.unlock();
            }
        }

        @Override
        public long currentRevision(String purpose) {
            lock.lock();
            try {
                return revisions.getOrDefault(purpose, 0L);
            } finally {
                lock.unlock();
            }
        }

        @Override
        public PublishResult append(String purpose, PartitionPlan plan, long effectiveFromMs, long effectiveToMs,
                                    long expectedRevision, String operator, PublishMode mode) {
            lock.lock();
            try {
                long current = revisions.getOrDefault(purpose, 0L);
                List<WarZoneSnapshot> list = versions.computeIfAbsent(purpose, key -> new ArrayList<>());
                if (!list.isEmpty()) {
                    WarZoneSnapshot last = list.get(list.size() - 1);
                    if (last.digest().equals(plan.digest()) && last.periodKey().equals(plan.periodKey())) {
                        return PublishResult.idempotent(current, last.snapshotVersion());
                    }
                }
                if (current != expectedRevision) {
                    return PublishResult.conflict(current,
                            "修订号已变化：期望 " + expectedRevision + "，当前 " + current);
                }
                if (!list.isEmpty()) {
                    WarZoneSnapshot last = list.get(list.size() - 1);
                    long end = EffectiveWindows.replacedEnd(last.effectiveFromMs(), effectiveFromMs);
                    list.set(list.size() - 1, new WarZoneSnapshot(last.purpose(), last.periodKey(),
                            last.snapshotVersion(), last.directoryVersion(), last.ruleVersion(),
                            last.effectiveFromMs(), end, last.warZones(), last.digest()));
                }
                long version = list.isEmpty() ? 1L : list.get(list.size() - 1).snapshotVersion() + 1L;
                list.add(WarZoneSnapshot.of(plan, version, effectiveFromMs, effectiveToMs));
                revisions.put(purpose, current + 1L);
                return PublishResult.published(current + 1L, version);
            } finally {
                lock.unlock();
            }
        }

        @Override
        public WarZoneSnapshot snapshotFor(String purpose, long atMs) {
            lock.lock();
            try {
                List<WarZoneSnapshot> list = versions.get(purpose);
                if (list != null) {
                    for (WarZoneSnapshot snapshot : list) {
                        if (snapshot.effectiveAt(atMs)) {
                            return snapshot;
                        }
                    }
                }
                throw new WarZoneNotPublishedException(purpose, atMs);
            } finally {
                lock.unlock();
            }
        }

        @Override
        public Optional<WarZoneSnapshot> latestFor(String purpose) {
            return latest(purpose);
        }

        @Override
        public Optional<WarZoneSnapshot> versionFor(String purpose, long snapshotVersion) {
            return snapshot(purpose, snapshotVersion);
        }

        @Override
        public WarZoneRef warZoneOf(String purpose, long atMs, int zoneId) {
            return snapshotFor(purpose, atMs).warZoneOf(zoneId);
        }
    }

    /** 承载方案存储的内存实现：版本号由存储分配，代次来自方案。 */
    static final class InMemoryPlacementStore implements PlacementRepository, PlacementQuery {

        private final ReentrantLock lock = new ReentrantLock();

        private final Map<String, PlacementSnapshot> latest = new HashMap<>();

        private final Map<String, Long> revisions = new HashMap<>();

        private final WarZoneQuery warZones;

        private final CrossNodeStore nodes;

        private final ShardLeaseStore leases;

        InMemoryPlacementStore(WarZoneQuery warZones, CrossNodeStore nodes, ShardLeaseStore leases) {
            this.warZones = warZones;
            this.nodes = nodes;
            this.leases = leases;
        }

        @Override
        public Optional<PlacementSnapshot> latest(String purpose, long snapshotVersion) {
            lock.lock();
            try {
                return Optional.ofNullable(latest.get(key(purpose, snapshotVersion)));
            } finally {
                lock.unlock();
            }
        }

        @Override
        public Optional<PlacementSnapshot> byVersion(String purpose, long snapshotVersion,
                                                     long placementVersion) {
            lock.lock();
            try {
                PlacementSnapshot found = latest.get(key(purpose, snapshotVersion));
                return found != null && found.placementVersion() == placementVersion
                        ? Optional.of(found) : Optional.empty();
            } finally {
                lock.unlock();
            }
        }

        @Override
        public Optional<Long> latestSnapshotVersion(String purpose) {
            return warZones.latestFor(purpose).map(WarZoneSnapshot::snapshotVersion);
        }

        @Override
        public NodeDirectory nodeDirectory() {
            return nodes.directory();
        }

        @Override
        public List<ShardLease> leasesOf(String nodeId) {
            return leases.leasesOf(nodeId);
        }

        @Override
        public PlacementPublishResult append(String purpose, PlacementPlan plan, long expectedRevision,
                                             String operator, boolean force) {
            lock.lock();
            try {
                long current = revisions.getOrDefault(purpose, 0L);
                String key = key(purpose, plan.snapshotVersion());
                PlacementSnapshot previous = latest.get(key);
                if (previous != null && previous.digest().equals(plan.digest())) {
                    return PlacementPublishResult.idempotent(current, previous.placementVersion());
                }
                if (current != expectedRevision) {
                    return PlacementPublishResult.conflict(current,
                            "承载方案修订号已变化：期望 " + expectedRevision + "，当前 " + current);
                }
                long version = previous == null ? 1L : previous.placementVersion() + 1L;
                latest.put(key, plan.toSnapshot(version));
                revisions.put(purpose, current + 1L);
                return PlacementPublishResult.published(current + 1L, version);
            } finally {
                lock.unlock();
            }
        }

        @Override
        public long currentRevision(String purpose, long snapshotVersion) {
            lock.lock();
            try {
                return revisions.getOrDefault(purpose, 0L);
            } finally {
                lock.unlock();
            }
        }

        private static String key(String purpose, long snapshotVersion) {
            return purpose + "#" + snapshotVersion;
        }
    }
    /** 租约存储的内存实现：本用例只走「发布方案 → 对齐租约」与看板读取。 */
    static final class InMemoryLeaseStore implements ShardLeaseStore {

        private final Map<ShardKey, ShardLease> leases = new LinkedHashMap<>();

        final List<GroupPlacement> aligned = new ArrayList<>();

        @Override
        public List<LeaseGrant> acquireOrRenew(String nodeId, long generation, List<ShardKey> shards, long nowMs,
                                               long leaseTtlMs) {
            throw new UnsupportedOperationException("本用例不覆盖续租路径（另有 LeaseManager 专项用例）");
        }

        @Override
        public boolean markMigrating(ShardKey key, long expectedEpoch, String targetNodeId, long nowMs) {
            throw new UnsupportedOperationException("本用例不覆盖交接路径（另有 LeaseManager 专项用例）");
        }

        @Override
        public Optional<ShardLease> completeHandoff(ShardKey key, long expectedEpoch, long nowMs, long leaseTtlMs,
                                                    String stateDigest) {
            throw new UnsupportedOperationException("本用例不覆盖交接路径（另有 LeaseManager 专项用例）");
        }

        @Override
        public Optional<ShardLease> revertHandoff(ShardKey key, long expectedEpoch, long nowMs, long leaseTtlMs) {
            throw new UnsupportedOperationException("本用例不覆盖交接回退路径（另有 LeaseManager 专项用例）");
        }

        @Override
        public Optional<ShardLease> reassign(ShardKey key, long expectedEpoch, String newOwnerNodeId, long nowMs,
                                             long leaseTtlMs, boolean force) {
            throw new UnsupportedOperationException("本用例不覆盖改主路径（另有 LeaseManager 专项用例）");
        }

        @Override
        public List<ShardLease> expiredActive(long nowMs, long graceMs, int limit) {
            return List.of();
        }

        @Override
        public List<ShardLease> leasesOf(String nodeId) {
            List<ShardLease> matched = new ArrayList<>();
            for (ShardLease lease : leases.values()) {
                if (lease.ownerNodeId().equals(nodeId)) {
                    matched.add(lease);
                }
            }
            return List.copyOf(matched);
        }

        @Override
        public void alignWithPlacement(String purpose, long snapshotVersion, List<GroupPlacement> placements,
                                       long nowMs, long leaseTtlMs) {
            aligned.clear();
            aligned.addAll(placements);
            for (GroupPlacement placement : placements) {
                ShardKey key = new ShardKey(purpose, snapshotVersion, placement.groupIndex());
                leases.put(key, new ShardLease(purpose, snapshotVersion, placement.groupIndex(),
                        placement.ownerNodeId(), placement.ownerEpoch(), LeaseState.ACTIVE, "",
                        nowMs + leaseTtlMs));
            }
        }
    }

    /** 节点目录的内存实现。 */
    static final class InMemoryNodeStore implements CrossNodeStore {

        private final Map<String, CrossNodeInfo> nodes = new LinkedHashMap<>();

        @Override
        public NodeDirectory directory() {
            return new NodeDirectory(new ArrayList<>(nodes.values()));
        }

        @Override
        public Optional<CrossNodeInfo> node(String nodeId) {
            return Optional.ofNullable(nodes.get(nodeId));
        }

        @Override
        public CrossNodeInfo registerOrHeartbeat(CrossNodeInfo node, long nowMs) {
            nodes.put(node.nodeId(), node);
            return node;
        }
    }

    /** 承载策略的内存实现。 */
    static final class InMemoryPolicyStore implements PlacementPolicyStore {

        private final Map<String, PlacementPolicy> policies = new LinkedHashMap<>();

        InMemoryPolicyStore(PlacementPolicy... registered) {
            for (PlacementPolicy policy : registered) {
                policies.put(policy.purpose(), policy);
            }
        }

        @Override
        public Optional<PlacementPolicy> policy(String purpose) {
            return Optional.ofNullable(policies.get(purpose));
        }

        @Override
        public void save(PlacementPolicy policy, String operator, long nowMs) {
            policies.put(policy.purpose(), policy);
        }
    }

    /** 结构化日志替身：按 event 断言「审计有没有发」。 */
    static final class RecordingSink implements LogSink {

        private final List<String> events = new ArrayList<>();

        @Override
        public void log(LogLevel level, String event, Map<String, Object> fields) {
            events.add(level + " " + event);
        }

        boolean hasEvent(String event) {
            for (String logged : events) {
                if (logged.endsWith(event)) {
                    return true;
                }
            }
            return false;
        }
    }
}