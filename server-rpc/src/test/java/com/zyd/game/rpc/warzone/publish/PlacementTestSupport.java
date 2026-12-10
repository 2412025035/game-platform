package com.zyd.game.rpc.warzone.publish;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import com.zyd.game.base.util.LogLevel;
import com.zyd.game.base.util.LogSink;
import com.zyd.game.misc.warzone.PartitionPlan;
import com.zyd.game.misc.warzone.RemainderPolicy;
import com.zyd.game.misc.warzone.WarZonePartitionCalculator;
import com.zyd.game.misc.warzone.WarZoneRule;
import com.zyd.game.misc.warzone.WarZoneSnapshot;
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
import com.zyd.game.misc.zone.ZoneDefinition;
import com.zyd.game.misc.zone.ZoneDirectorySnapshot;
import com.zyd.game.misc.zone.ZoneUnitDefinition;
import com.zyd.game.misc.zone.ZoneStatus;
import com.zyd.game.rpc.warzone.store.CrossNodeStore;
import com.zyd.game.rpc.warzone.store.PlacementPolicyStore;
import com.zyd.game.rpc.warzone.store.ShardLeaseStore;

/**
 * 承载分片用例的内存替身。
 *
 * <p>为什么不用真库：这部分最该被 1:1 验证的是「判定顺序」（宽限期、挑备、只升不降），
 * 它们与 SQL 无关；用真库会让每条判定都要起一次数据库，从而没人愿意写敏感性验证。
 */
final class PlacementTestSupport {

    static final long T0 = 1_000L * 86_400_000L;

    private PlacementTestSupport() {
    }

    static ZoneDirectorySnapshot zones(int count) {
        List<ZoneDefinition> zones = new ArrayList<>(count);
        List<ZoneUnitDefinition> resources = new ArrayList<>(count);
        for (int zoneId = 1; zoneId <= count; zoneId++) {
            zones.add(new ZoneDefinition(zoneId, "zone-" + zoneId, T0, ZoneStatus.OPEN, zoneId, null));
            resources.add(new ZoneUnitDefinition(zoneId, List.of(zoneId)));
        }
        return new ZoneDirectorySnapshot(1L, T0, zones, resources);
    }

    static WarZoneSnapshot snapshot(String purpose, int zoneCount, int groupSize) {
        WarZoneRule rule = new WarZoneRule.OpenTimeGrouped(purpose, "2026-W50", 1L, groupSize, 0,
                RemainderPolicy.REJECT, Set.of(ZoneStatus.OPEN));
        PartitionPlan plan = WarZonePartitionCalculator.plan(rule, zones(zoneCount), T0 + 10 * 86_400_000L);
        return WarZoneSnapshot.of(plan, 1L, 0L, -1L);
    }

    static CrossNodeInfo node(String nodeId, CrossNodeRole role, String pool, String... purposes) {
        return new CrossNodeInfo(nodeId, role, CrossNodeStatus.UP, Set.of(pool), Set.of(purposes), 1,
                "10.0.0.1", 9000, 1L);
    }

    static PlacementPolicy policy(String purpose, String nodePool, String standbyPool, int maxZonesPerNode) {
        return new PlacementPolicy(purpose, 1L, nodePool, standbyPool,
                com.zyd.game.misc.warzone.placement.AutoPlacementStrategy.CONTIGUOUS_PACK, maxZonesPerNode, 0,
                false, List.of());
    }

    /** 记录所有写侧动作的内存实现。 */
    static final class RecordingRepo implements PlacementQuery, PlacementRepository {

        private PlacementSnapshot latest;
        private long revision;
        private long nextPlacementVersion = 1L;
        final List<List<GroupPlacement>> aligned = new ArrayList<>();
        PlacementPublishResult override;

        void seed(PlacementSnapshot snapshot) {
            this.latest = snapshot;
            this.revision = 1L;
            this.nextPlacementVersion = snapshot.placementVersion() + 1;
        }

        @Override
        public Optional<PlacementSnapshot> latest(String purpose, long snapshotVersion) {
            return latest != null && latest.purpose().equals(purpose)
                    && latest.snapshotVersion() == snapshotVersion ? Optional.of(latest) : Optional.empty();
        }

        @Override
        public Optional<PlacementSnapshot> byVersion(String purpose, long snapshotVersion, long placementVersion) {
            return latest != null && latest.placementVersion() == placementVersion
                    ? Optional.of(latest) : Optional.empty();
        }

        @Override
        public Optional<Long> latestSnapshotVersion(String purpose) {
            return latest == null ? Optional.empty() : Optional.of(latest.snapshotVersion());
        }

        @Override
        public NodeDirectory nodeDirectory() {
            return NodeDirectory.empty();
        }

        @Override
        public List<ShardLease> leasesOf(String nodeId) {
            return List.of();
        }

        @Override
        public PlacementPublishResult append(String purpose, PlacementPlan plan, long expectedRevision,
                                             String operator, boolean force) {
            if (override != null) {
                return override;
            }
            long version = nextPlacementVersion++;
            revision++;
            latest = plan.toSnapshot(version);
            return PlacementPublishResult.published(revision, version);
        }

        @Override
        public long currentRevision(String purpose, long snapshotVersion) {
            return revision;
        }
    }

    /** 记录对齐调用的租约替身。 */
    static final class MemLeaseStore implements ShardLeaseStore {

        final Map<ShardKey, ShardLease> leases = new LinkedHashMap<>();

        /** 交接前的持有者（对账不通过时回退用）。 */
        final Map<ShardKey, String> previousNodes = new LinkedHashMap<>();
        final List<GroupPlacement> aligned = new ArrayList<>();
        Runnable onAlign = () -> { };

        void put(ShardLease lease) {
            leases.put(lease.key(), lease);
        }

        @Override
        public List<LeaseGrant> acquireOrRenew(String nodeId, long generation, List<ShardKey> shards, long nowMs,
                                               long leaseTtlMs) {
            throw new UnsupportedOperationException("本替身只用于巡检与对齐路径");
        }

        @Override
        public boolean markMigrating(ShardKey key, long expectedEpoch, String targetNodeId, long nowMs) {
            ShardLease current = leases.get(key);
            if (current == null || current.ownerEpoch() != expectedEpoch) {
                return false;
            }
            leases.put(key, new ShardLease(key.purpose(), key.snapshotVersion(), key.groupIndex(),
                    current.ownerNodeId(), current.ownerEpoch(), LeaseState.MIGRATING, targetNodeId,
                    current.leaseExpireAtMs()));
            return true;
        }

        @Override
        public Optional<ShardLease> completeHandoff(ShardKey key, long expectedEpoch, long nowMs, long leaseTtlMs,
                                                    String stateDigest) {
            ShardLease current = leases.get(key);
            if (current == null || current.state() != LeaseState.MIGRATING) {
                return Optional.empty();
            }
            previousNodes.put(key, current.ownerNodeId());
            ShardLease switched = new ShardLease(key.purpose(), key.snapshotVersion(), key.groupIndex(),
                    current.targetNodeId(), current.ownerEpoch() + 1, LeaseState.ACTIVE, "", nowMs + leaseTtlMs,
                    stateDigest == null ? "" : stateDigest);
            leases.put(key, switched);
            return Optional.of(switched);
        }

        @Override
        public Optional<ShardLease> revertHandoff(ShardKey key, long expectedEpoch, long nowMs, long leaseTtlMs) {
            ShardLease current = leases.get(key);
            String previous = previousNodes.get(key);
            if (current == null || previous == null || current.ownerEpoch() != expectedEpoch) {
                return Optional.empty();
            }
            ShardLease reverted = new ShardLease(key.purpose(), key.snapshotVersion(), key.groupIndex(),
                    previous, current.ownerEpoch() + 1, LeaseState.ACTIVE, "", nowMs + leaseTtlMs, "");
            leases.put(key, reverted);
            previousNodes.remove(key);
            return Optional.of(reverted);
        }

        @Override
        public Optional<ShardLease> reassign(ShardKey key, long expectedEpoch, String newOwnerNodeId, long nowMs,
                                             long leaseTtlMs, boolean force) {
            ShardLease current = leases.get(key);
            if (current == null || current.ownerEpoch() != expectedEpoch) {
                return Optional.empty();
            }
            ShardLease switched = new ShardLease(key.purpose(), key.snapshotVersion(), key.groupIndex(),
                    newOwnerNodeId, current.ownerEpoch() + 1, LeaseState.ACTIVE, "", nowMs + leaseTtlMs);
            leases.put(key, switched);
            return Optional.of(switched);
        }

        @Override
        public List<ShardLease> expiredActive(long nowMs, long graceMs, int limit) {
            List<ShardLease> expired = new ArrayList<>();
            for (ShardLease lease : leases.values()) {
                if (lease.state() == LeaseState.ACTIVE && lease.leaseExpireAtMs() <= nowMs - graceMs
                        && expired.size() < limit) {
                    expired.add(lease);
                }
            }
            return expired;
        }

        @Override
        public List<ShardLease> leasesOf(String nodeId) {
            return List.of();
        }

        @Override
        public void alignWithPlacement(String purpose, long snapshotVersion, List<GroupPlacement> placements,
                                       long nowMs, long leaseTtlMs) {
            aligned.addAll(placements);
            onAlign.run();
        }
    }

    static final class MemNodeStore implements CrossNodeStore {

        private final Map<String, CrossNodeInfo> nodes = new LinkedHashMap<>();

        MemNodeStore(CrossNodeInfo... registered) {
            for (CrossNodeInfo node : registered) {
                nodes.put(node.nodeId(), node);
            }
        }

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

    static final class MemPolicyStore implements PlacementPolicyStore {

        private final Map<String, PlacementPolicy> policies = new LinkedHashMap<>();

        MemPolicyStore(PlacementPolicy... registered) {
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

    static final class RecordingLogSink implements LogSink {

        final List<String> events = new ArrayList<>();

        @Override
        public void log(LogLevel level, String event, Map<String, Object> fields) {
            events.add(level + " " + event);
        }

        boolean contains(String fragment) {
            for (String event : events) {
                if (event.contains(fragment)) {
                    return true;
                }
            }
            return false;
        }
    }
}
