package com.zyd.game.gm.warzone;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import com.zyd.game.misc.warzone.WarZoneSnapshot;
import com.zyd.game.misc.warzone.placement.CrossNodeInfo;
import com.zyd.game.misc.warzone.placement.PlacementPlan;
import com.zyd.game.misc.warzone.placement.PlacementPublishResult;
import com.zyd.game.misc.warzone.placement.PlacementSnapshot;
import com.zyd.game.misc.warzone.placement.ShardKey;
import com.zyd.game.misc.warzone.placement.ShardLease;

/**
 * {@link WarZoneControl} 的替身：记录最后一次调用的入参，并按字段返回预设结果。
 *
 * <p>抽成顶层类而不是测试类的内部类，是因为控制器与业务逻辑两条用例都要用它 ——
 * 各写一份的下场是「一边加了字段、另一边还在测旧行为」。
 *
 * <p>非线程安全：只给单线程用例用。
 */
final class FakeWarZoneControl implements WarZoneControl {

    List<WarZoneSnapshot> snapshots = List.of();

    PlacementSnapshot placement;

    List<CrossNodeInfo> nodes = List.of();

    List<ShardLease> leases = List.of();

    PlacementPlan publishedPlan;

    long publishedRevision;

    String publishedOperator;

    boolean publishedForce;

    PlacementPublishResult publishResult = PlacementPublishResult.published(3L, 9L);

    ShardKey switchKey;

    long switchEpoch;

    String switchTarget;

    String switchOperator;

    String switchReason;

    boolean switchForce;

    WarZoneControl.SwitchoverResult switchResult = new WarZoneControl.SwitchoverResult(true, 6L, "cross-2",
            "MIGRATING", "已进入 MIGRATING");

    @Override
    public List<WarZoneSnapshot> recentSnapshots(String purpose, int limit) {
        return snapshots;
    }

    @Override
    public Optional<PlacementSnapshot> placement(String purpose, long snapshotVersion) {
        return Optional.ofNullable(placement);
    }

    @Override
    public List<CrossNodeInfo> nodes(String pool) {
        return nodes;
    }

    @Override
    public List<ShardLease> leasesOf(String nodeId) {
        List<ShardLease> matched = new ArrayList<>();
        for (ShardLease lease : leases) {
            if (lease.ownerNodeId().equals(nodeId)) {
                matched.add(lease);
            }
        }
        return matched;
    }

    @Override
    public PlacementPublishResult publishPlacement(PlacementPlan plan, long expectedRevision, String operator,
                                                   boolean force) {
        this.publishedPlan = plan;
        this.publishedRevision = expectedRevision;
        this.publishedOperator = operator;
        this.publishedForce = force;
        return publishResult;
    }

    @Override
    public SwitchoverResult switchover(ShardKey key, long expectedEpoch, String targetNodeId, String operator,
                                       String reason, boolean force) {
        this.switchKey = key;
        this.switchEpoch = expectedEpoch;
        this.switchTarget = targetNodeId;
        this.switchOperator = operator;
        this.switchReason = reason;
        this.switchForce = force;
        return switchResult;
    }
}
