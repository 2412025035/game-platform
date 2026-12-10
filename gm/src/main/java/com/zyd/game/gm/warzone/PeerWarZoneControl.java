package com.zyd.game.gm.warzone;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import com.zyd.game.misc.warzone.WarZoneSnapshot;
import com.zyd.game.misc.warzone.placement.CrossNodeInfo;
import com.zyd.game.misc.warzone.placement.PlacementPlan;
import com.zyd.game.misc.warzone.placement.PlacementPublishResult;
import com.zyd.game.misc.warzone.placement.PlacementSnapshot;
import com.zyd.game.misc.warzone.placement.ShardKey;
import com.zyd.game.misc.warzone.placement.ShardLease;
import com.zyd.game.rpc.warzone.PlacementControlClient;
import com.zyd.game.rpc.warzone.PlacementQueryClient;
import com.zyd.game.rpc.warzone.WarZoneQueryClient;

/**
 * 用控制面 gRPC 实现 {@link WarZoneControl}。
 *
 * <p><b>为什么同时持三个客户端</b>：战区版本、承载方案、租约分属三个服务面（读两个、写一个）。
 * 合并成一个「万能客户端」会把「只想看版本」的进程也拿到切主能力，与仓库的读写分离同一条原则。
 *
 * <p><b>历史查询用大区间</b>：{@code ListWarZoneSnapshots} 只按生效区间过滤，
 * GM 页面要的是「最近 N 个版本」；用 {@code [0, Long.MAX_VALUE]} 再在本地截断，
 * 避免让控制面为分页再加一个协议方法。
 *
 * <p><b>并发</b>：三个客户端都线程安全；本类无状态。
 */
final class PeerWarZoneControl implements WarZoneControl {

    private final WarZoneQueryClient warzone;

    private final PlacementQueryClient placement;

    private final PlacementControlClient control;

    PeerWarZoneControl(String host, int port, long deadlineMs) {
        this.warzone = WarZoneQueryClient.connect(host, port, deadlineMs);
        this.placement = PlacementQueryClient.connect(host, port, deadlineMs);
        this.control = PlacementControlClient.connect(host, port, deadlineMs);
    }

    @Override
    public List<WarZoneSnapshot> recentSnapshots(String purpose, int limit) {
        Objects.requireNonNull(purpose, "purpose");
        List<WarZoneSnapshot> all = warzone.history(purpose, 0L, Long.MAX_VALUE);
        if (all.size() <= limit) {
            return all;
        }
        return List.copyOf(all.subList(all.size() - limit, all.size()));
    }

    @Override
    public Optional<PlacementSnapshot> placement(String purpose, long snapshotVersion) {
        Objects.requireNonNull(purpose, "purpose");
        if (snapshotVersion <= 0) {
            throw new IllegalArgumentException("snapshotVersion 必须为正：" + snapshotVersion);
        }
        return placement.placement(purpose, snapshotVersion, 0L);
    }

    @Override
    public List<CrossNodeInfo> nodes(String pool) {
        return placement.nodeDirectory(pool == null ? "" : pool);
    }

    @Override
    public List<ShardLease> leasesOf(String nodeId) {
        Objects.requireNonNull(nodeId, "nodeId");
        return placement.activeShards(nodeId);
    }

    @Override
    public PlacementPublishResult publishPlacement(PlacementPlan plan, long expectedRevision, String operator,
                                                   boolean force) {
        return control.publishPlacement(plan, expectedRevision, operator, force);
    }

    @Override
    public SwitchoverResult switchover(ShardKey key, long expectedEpoch, String targetNodeId, String operator,
                                       String reason, boolean force) {
        PlacementControlClient.SwitchoverResult result = control.switchover(key, expectedEpoch, targetNodeId,
                operator, reason, force);
        return new SwitchoverResult(result.accepted(), result.ownerEpoch(), result.ownerNodeId(), result.state(),
                result.message());
    }

    /** 全部租约（诊断用：GM 想一次看完整张表时）。 */
    List<ShardLease> allLeases(List<String> nodeIds) {
        List<ShardLease> all = new ArrayList<>();
        for (String nodeId : nodeIds) {
            all.addAll(leasesOf(nodeId));
        }
        return List.copyOf(all);
    }

    @Override
    public void close() {
        warzone.close();
        placement.close();
        control.close();
    }
}
