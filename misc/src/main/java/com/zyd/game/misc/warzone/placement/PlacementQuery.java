package com.zyd.game.misc.warzone.placement;

import java.util.List;
import java.util.Optional;

/**
 * 承载方案的<b>只读查询</b>：游戏服路由、跨服宿主装载、GM 页面都用它。
 *
 * <p><b>为什么不带写方法</b>：与 {@code WarZoneQuery} 同一条边界 —— 只引这个接口的进程
 * 在编译期就拿不到发布能力，比靠评审盯「别调写方法」可靠。
 *
 * <p><b>并发</b>：实现必须线程安全（gRPC 线程池并发进入）。
 */
public interface PlacementQuery {

    /**
     * 某个战区版本下最新的承载方案。
     *
     * @param snapshotVersion 必须为正；{@code 0} 的「取最新战区版本」由调用方先解析，
     *                        本接口不替调用方猜（猜错会让「按版本启动」变成「按当前启动」）
     */
    Optional<PlacementSnapshot> latest(String purpose, long snapshotVersion);

    /** 指定版本的承载方案。 */
    Optional<PlacementSnapshot> byVersion(String purpose, long snapshotVersion, long placementVersion);

    /** 某个用途当前最新已发布的战区快照版本；从未发布返回空。 */
    Optional<Long> latestSnapshotVersion(String purpose);

    /** 节点目录（全部节点，按 nodeId 升序）。 */
    NodeDirectory nodeDirectory();

    /** 某节点持有的租约（{@code ACTIVE} 与 {@code MIGRATING}）。 */
    List<ShardLease> leasesOf(String nodeId);
}
