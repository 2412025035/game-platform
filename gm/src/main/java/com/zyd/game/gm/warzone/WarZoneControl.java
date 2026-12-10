package com.zyd.game.gm.warzone;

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
 * 控制面的<b>操作端口</b>（GM 侧只认这个接口）。
 *
 * <p><b>为什么抽一层</b>：gRPC 客户端是 final 具体类，直接在服务里 new 会让 GM 的读写逻辑
 * 只能靠起一个真实控制面来测。端口让「发布参数怎么组装、拒绝怎么映射」可以用替身做 1:1 验证。
 *
 * <p><b>不重试</b>：发布与切主都可能推进代次/版本；重试必须由人看着结果决定（页面刷新后再点）。
 */
public interface WarZoneControl extends AutoCloseable {

    /** 最近的发布版本（按版本升序或降序由实现决定；GM 页面自会排序）。 */
    List<WarZoneSnapshot> recentSnapshots(String purpose, int limit);

    /** 某个战区版本下最新的承载方案。 */
    Optional<PlacementSnapshot> placement(String purpose, long snapshotVersion);

    /** 节点目录；{@code pool} 为空 = 全部。 */
    List<CrossNodeInfo> nodes(String pool);

    /** 某节点持有的租约（ACTIVE / MIGRATING）。 */
    List<ShardLease> leasesOf(String nodeId);

    /** 发布承载方案。 */
    PlacementPublishResult publishPlacement(PlacementPlan plan, long expectedRevision, String operator,
                                            boolean force);

    /** 手工切主 / 应急强切。 */
    SwitchoverResult switchover(ShardKey key, long expectedEpoch, String targetNodeId, String operator,
                                String reason, boolean force);

    /**
     * 切主结论（与 {@code PlacementControlClient.SwitchoverResult} 同形）。
     *
     * @param accepted    控制面是否接受（{@code false} 时看 {@code message}）
     * @param ownerEpoch  切主后的代次
     * @param ownerNodeId 切主后的承载节点 id
     * @param state       切主后的租约状态（正常是 {@code MIGRATING}，等新主接手）
     * @param message     结论说明
     */
    record SwitchoverResult(boolean accepted, long ownerEpoch, String ownerNodeId, String state, String message) {
    }

    @Override
    default void close() {
    }
}
