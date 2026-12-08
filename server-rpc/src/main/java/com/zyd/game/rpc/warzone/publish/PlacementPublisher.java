package com.zyd.game.rpc.warzone.publish;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import com.zyd.game.misc.warzone.WarZoneSnapshot;
import com.zyd.game.misc.warzone.placement.GroupPlacement;
import com.zyd.game.misc.warzone.placement.NodeDirectory;
import com.zyd.game.misc.warzone.placement.PlacementException;
import com.zyd.game.misc.warzone.placement.PlacementPlan;
import com.zyd.game.misc.warzone.placement.PlacementPolicy;
import com.zyd.game.misc.warzone.placement.PlacementPublishResult;
import com.zyd.game.misc.warzone.placement.PlacementQuery;
import com.zyd.game.misc.warzone.placement.PlacementRepository;
import com.zyd.game.misc.warzone.placement.PlacementSnapshot;
import com.zyd.game.misc.warzone.placement.ShardKey;
import com.zyd.game.misc.warzone.placement.ShardPlacementCalculator;
import com.zyd.game.rpc.warzone.store.CrossNodeStore;
import com.zyd.game.rpc.warzone.store.PlacementPolicyStore;
import com.zyd.game.rpc.warzone.store.ShardLeaseStore;

/**
 * <b>承载方案的发布编排</b>：读策略与节点目录 → 纯计算 → 写入 → 对齐租约。
 *
 * <p><b>它不含判定</b>：铺排规则在 {@link ShardPlacementCalculator}（纯函数），
 * 版本分配与乐观锁在存储实现里。本类只做「把三样输入凑齐、把结论落下去」。
 *
 * <p><b>为什么写完之后要立刻对齐租约</b>：读取方（跨服宿主）按租约接活。
 * 如果方案发布了而租约没跟上，新节点会发现自己「被指派了但拿不到租约」，
 * 而旧节点仍持有租约继续写 —— 那正是要防的双写窗口。
 *
 * <p><b>并发</b>：无状态（依赖的三个对象都要求线程安全），可多线程共享。
 */
public final class PlacementPublisher {

    private final PlacementQuery query;

    private final PlacementRepository repository;

    private final PlacementPolicyStore policies;

    private final CrossNodeStore nodes;

    private final ShardLeaseStore leases;

    private final long leaseTtlMs;

    public PlacementPublisher(PlacementQuery query, PlacementRepository repository,
                              PlacementPolicyStore policies, CrossNodeStore nodes, ShardLeaseStore leases,
                              long leaseTtlMs) {
        this.query = Objects.requireNonNull(query, "query");
        this.repository = Objects.requireNonNull(repository, "repository");
        this.policies = Objects.requireNonNull(policies, "policies");
        this.nodes = Objects.requireNonNull(nodes, "nodes");
        this.leases = Objects.requireNonNull(leases, "leases");
        if (leaseTtlMs <= 0) {
            throw new IllegalArgumentException("leaseTtlMs 必须为正：" + leaseTtlMs);
        }
        this.leaseTtlMs = leaseTtlMs;
    }

    /** 策略（没有就是空：不替调用方猜默认值）。 */
    public Optional<PlacementPolicy> policy(String purpose) {
        return policies.policy(purpose);
    }

    /** 节点目录快照。 */
    public NodeDirectory directory() {
        return nodes.directory();
    }

    /**
     * 计算一次承载方案（不写入）。
     *
     * @throws PlacementException 策略缺失或校验失败（由 {@link ShardPlacementCalculator} 抛出）
     */
    public PlacementPlan preview(WarZoneSnapshot snapshot) {
        Objects.requireNonNull(snapshot, "snapshot");
        PlacementPolicy policy = policies.policy(snapshot.purpose()).orElseThrow(() ->
                new IllegalStateException("用途 " + snapshot.purpose() + " 没有承载策略（cross_placement_policy 无行）"));
        Optional<PlacementSnapshot> previous = query.latest(snapshot.purpose(), snapshot.snapshotVersion());
        return ShardPlacementCalculator.plan(snapshot, policy, nodes.directory().nodes(), previous);
    }

    /** 发布一份已算好的方案，并在成功后对齐租约。 */
    public PlacementPublishResult publish(PlacementPlan plan, long expectedRevision, String operator, boolean force) {
        Objects.requireNonNull(plan, "plan");
        PlacementPublishResult result = repository.append(plan.purpose(), plan, expectedRevision, operator, force);
        if (result.placementVersion() > 0) {
            leases.alignWithPlacement(plan.purpose(), plan.snapshotVersion(), plan.placements(),
                    System.currentTimeMillis(), leaseTtlMs);
        }
        return result;
    }

    /**
     * 只改一个组的承载节点并重发方案（故障接管 / 手工切主之后的对齐）。
     *
     * <p>为什么必须重发：承载方案是「意图」，租约是「事实」。只改租约会让方案与事实长期不一致，
     * 下一个节点按方案续租时会发现自己「不在方案里」而拒绝接活。
     *
     * @return 是否成功重发；方案不存在或组不在方案里时返回空
     */
    public Optional<PlacementPublishResult> republishOwner(ShardKey key, String newOwnerNodeId, long newEpoch,
                                                           String operator) {
        Optional<PlacementSnapshot> latest = query.latest(key.purpose(), key.snapshotVersion());
        if (latest.isEmpty()) {
            return Optional.empty();
        }
        PlacementSnapshot previous = latest.get();
        List<GroupPlacement> updated = new ArrayList<>(previous.placements().size());
        boolean found = false;
        for (GroupPlacement placement : previous.placements()) {
            if (placement.groupIndex() == key.groupIndex()) {
                updated.add(new GroupPlacement(placement.groupIndex(), newOwnerNodeId, newEpoch));
                found = true;
            } else {
                updated.add(placement);
            }
        }
        if (!found) {
            return Optional.empty();
        }
        PlacementPlan plan = PlacementPlan.rebuild(key.purpose(), key.snapshotVersion(), previous.policyVersion(),
                updated, previous);
        PlacementPublishResult result = repository.append(key.purpose(), plan,
                repository.currentRevision(key.purpose(), key.snapshotVersion()), operator, true);
        return Optional.of(result);
    }
}
