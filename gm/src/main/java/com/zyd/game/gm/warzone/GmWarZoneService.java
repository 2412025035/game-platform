package com.zyd.game.gm.warzone;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import com.zyd.game.misc.warzone.WarZoneSnapshot;
import com.zyd.game.misc.warzone.placement.CrossNodeInfo;
import com.zyd.game.misc.warzone.placement.GroupPlacement;
import com.zyd.game.misc.warzone.placement.PlacementPlan;
import com.zyd.game.misc.warzone.placement.PlacementPublishResult;
import com.zyd.game.misc.warzone.placement.PlacementSnapshot;
import com.zyd.game.misc.warzone.placement.ShardKey;
import com.zyd.game.misc.warzone.placement.ShardLease;

/**
 * 战区工作台的业务逻辑：查版本 / 查承载看板 / 发布承载 / 手工切主。
 *
 * <p><b>不含 Spring</b>：控制器只做参数与身份，本类只做校验与转调 —— 这样发布参数怎么组装、
 * 拒绝怎么映射可以用替身做 1:1 验证，不必起一个真实控制面。
 *
 * <p><b>摘要与差异由谁算</b>：{@link PlacementPlan#rebuild} 按与计算器同一口径重算
 * （页面传来的内容不参与摘要），差异与上一版比较。让调用方自己拼摘要，会让「页面上的差异」
 * 与「发布记录里的差异」变成两套算法。
 *
 * <p><b>并发</b>：无状态；依赖的 {@link WarZoneControl} 要求线程安全。
 */
public final class GmWarZoneService {

    private final WarZoneControl control;

    private final int historyLimit;

    public GmWarZoneService(WarZoneControl control, int historyLimit) {
        this.control = Objects.requireNonNull(control, "control");
        if (historyLimit <= 0) {
            throw new IllegalArgumentException("historyLimit 必须为正：" + historyLimit);
        }
        this.historyLimit = historyLimit;
    }

    /** 最近发布的战区版本（最多 {@code historyLimit} 个）。 */
    public List<GmWarZoneViews.WarZoneVersion> versions(String purpose) {
        requirePurpose(purpose);
        List<WarZoneSnapshot> snapshots = control.recentSnapshots(purpose, historyLimit);
        List<GmWarZoneViews.WarZoneVersion> views = new ArrayList<>(snapshots.size());
        for (WarZoneSnapshot snapshot : snapshots) {
            views.add(GmWarZoneViews.WarZoneVersion.of(snapshot));
        }
        return List.copyOf(views);
    }

    /** 承载看板（方案 + 节点 + 租约）；该版本没有承载方案时返回空。 */
    public Optional<GmWarZoneViews.PlacementBoard> board(String purpose, long snapshotVersion) {
        requirePurpose(purpose);
        if (snapshotVersion <= 0) {
            throw new IllegalArgumentException("snapshotVersion 必须为正：" + snapshotVersion);
        }
        Optional<PlacementSnapshot> placement = control.placement(purpose, snapshotVersion);
        if (placement.isEmpty()) {
            return Optional.empty();
        }
        List<CrossNodeInfo> nodes = control.nodes("");
        List<ShardLease> leases = new ArrayList<>();
        for (CrossNodeInfo node : nodes) {
            leases.addAll(control.leasesOf(node.nodeId()));
        }
        return Optional.of(GmWarZoneViews.PlacementBoard.of(placement.get(), nodes, leases));
    }

    /** 节点目录。 */
    public List<GmWarZoneViews.Node> nodes(String pool) {
        List<CrossNodeInfo> nodes = control.nodes(pool == null ? "" : pool);
        List<GmWarZoneViews.Node> views = new ArrayList<>(nodes.size());
        for (CrossNodeInfo node : nodes) {
            views.add(GmWarZoneViews.Node.of(node));
        }
        return List.copyOf(views);
    }

    /** 某节点持有的租约。 */
    public List<GmWarZoneViews.Lease> leases(String nodeId) {
        if (nodeId == null || nodeId.isBlank()) {
            throw new IllegalArgumentException("nodeId 不能为空");
        }
        List<ShardLease> leases = control.leasesOf(nodeId);
        List<GmWarZoneViews.Lease> views = new ArrayList<>(leases.size());
        for (ShardLease lease : leases) {
            views.add(GmWarZoneViews.Lease.of(lease));
        }
        return List.copyOf(views);
    }

    /**
     * 发布承载方案。
     *
     * @throws IllegalArgumentException 参数不合法（控制器映射成 400）
     */
    public GmWarZoneViews.PublishOutcome publish(String purpose, GmWarZoneRequests.PublishPlacement request,
                                                 String operator) {
        requirePurpose(purpose);
        requireOperator(operator);
        Objects.requireNonNull(request, "request");
        if (request.snapshotVersion() <= 0) {
            throw new IllegalArgumentException("snapshotVersion 必须为正：" + request.snapshotVersion());
        }
        if (request.policyVersion() <= 0) {
            throw new IllegalArgumentException("policyVersion 必须为正：" + request.policyVersion());
        }
        requireReason(request.reason());
        if (request.groups() == null || request.groups().isEmpty()) {
            throw new IllegalArgumentException("groups 不能为空：发布一份没有任何归属的承载方案只会把活动停掉");
        }
        List<GroupPlacement> placements = new ArrayList<>(request.groups().size());
        for (GmWarZoneRequests.PublishPlacement.PlacementGroup group : request.groups()) {
            placements.add(new GroupPlacement(group.groupIndex(), group.ownerNodeId(), group.ownerEpoch()));
        }
        PlacementSnapshot previous = control.placement(purpose, request.snapshotVersion()).orElse(null);
        PlacementPlan plan = PlacementPlan.rebuild(purpose, request.snapshotVersion(), request.policyVersion(),
                placements, previous);
        PlacementPublishResult result = control.publishPlacement(plan, request.expectedRevision(), operator,
                request.force());
        return new GmWarZoneViews.PublishOutcome(result.published(), result.revision(), result.placementVersion(),
                result.reason());
    }

    /**
     * 手工切主。
     *
     * @throws IllegalArgumentException 参数不合法（控制器映射成 400）
     */
    public GmWarZoneViews.SwitchoverOutcome switchover(String purpose, long snapshotVersion, int groupIndex,
                                                       GmWarZoneRequests.Switchover request, String operator) {
        requirePurpose(purpose);
        requireOperator(operator);
        Objects.requireNonNull(request, "request");
        if (snapshotVersion <= 0) {
            throw new IllegalArgumentException("snapshotVersion 必须为正：" + snapshotVersion);
        }
        if (groupIndex < 0) {
            throw new IllegalArgumentException("groupIndex 不能为负：" + groupIndex);
        }
        if (request.expectedEpoch() <= 0) {
            throw new IllegalArgumentException("expectedEpoch 必须为正（页面上的当前代次）：" + request.expectedEpoch());
        }
        if (request.targetNodeId() == null || request.targetNodeId().isBlank()) {
            throw new IllegalArgumentException("targetNodeId 不能为空");
        }
        requireReason(request.reason());
        ShardKey key = new ShardKey(purpose, snapshotVersion, groupIndex);
        WarZoneControl.SwitchoverResult result = control.switchover(key, request.expectedEpoch(),
                request.targetNodeId(), operator, request.reason(), request.force());
        return new GmWarZoneViews.SwitchoverOutcome(result.accepted(), result.ownerEpoch(), result.ownerNodeId(),
                result.state(), result.message());
    }

    private static void requirePurpose(String purpose) {
        if (purpose == null || purpose.isBlank()) {
            throw new IllegalArgumentException("purpose 不能为空");
        }
    }

    private static void requireOperator(String operator) {
        if (operator == null || operator.isBlank()) {
            throw new IllegalArgumentException("operator 不能为空（由认证会话产生）");
        }
    }

    private static void requireReason(String reason) {
        if (reason == null || reason.isBlank()) {
            throw new IllegalArgumentException("reason 不能为空：写操作要能回答「为什么改」");
        }
    }
}
