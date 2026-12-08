package com.zyd.game.rpc.warzone.store;

import java.util.List;
import java.util.Optional;

import com.zyd.game.misc.warzone.placement.GroupPlacement;
import com.zyd.game.misc.warzone.placement.LeaseGrant;
import com.zyd.game.misc.warzone.placement.ShardKey;
import com.zyd.game.misc.warzone.placement.ShardLease;

/**
 * 分片租约的存储端口：控制面（续租判定、交接、切主、巡检）与跨服宿主（申请/续租）共用。
 *
 * <p><b>为什么它是接口而不是直接一个 Jdbc 类</b>：租约判定是这套架构里最容易写错的一段
 * （代次单调、过期接管、交接三态）。接口让它可以用内存替身做 1:1 敏感性验证，
 * 不必每改一行判定就起一次数据库。
 */
public interface ShardLeaseStore {

    /**
     * 申请或续租一组分片。
     *
     * <p>判定顺序（每一条都对应一种真实事故）：
     * <ol>
     *   <li>该节点未注册或状态不是 {@code UP} → 拒绝（防止已下线节点续命）；</li>
     *   <li>承载方案里这个组不属于该节点 → 拒绝（租约只颁给被指派者，否则任何节点都能抢）；</li>
     *   <li>租约不存在 → 按方案代次创建 {@code ACTIVE}；</li>
     *   <li>持有者是本节点且 {@code ACTIVE} → 续期，代次不变；</li>
     *   <li>持有者是本节点且 {@code MIGRATING} → 不续，回 {@link com.zyd.game.misc.warzone.placement.LeaseDirective#DRAIN}；</li>
     *   <li>持有者是别人且未过期 → 拒绝；代次已高于本节点已知值 → 回 {@code FENCE}；</li>
     *   <li>持有者是别人但已过期 → 接管，代次 +1（这就是自动接管）。</li>
     * </ol>
     */
    List<LeaseGrant> acquireOrRenew(String nodeId, long generation, List<ShardKey> shards, long nowMs, long leaseTtlMs);

    /** 把 {@code ACTIVE} 置为 {@code MIGRATING}（记录目标）；按代次做乐观锁。 */
    boolean markMigrating(ShardKey key, long expectedEpoch, String targetNodeId, long nowMs);

    /**
     * 原主刷库完成后的交接：{@code MIGRATING} 且代次匹配 → 交给目标节点，代次 +1。
     *
     * @return 切换后的租约；代次不匹配或状态不对返回空（原主可能已经被判失联并切走）
     */
    Optional<ShardLease> completeHandoff(ShardKey key, long expectedEpoch, long nowMs, long leaseTtlMs);

    /**
     * 直接改主：自动接管与手工应急强切都用它。
     *
     * @param force {@code true} = 忽略「原主仍在 ACTIVE」的状态要求（应急强切）；
     *              {@code false} = 只允许在已过期或已是 {@code MIGRATING} 时改
     * @return 改后的租约；乐观锁失败返回空
     */
    Optional<ShardLease> reassign(ShardKey key, long expectedEpoch, String newOwnerNodeId, long nowMs,
                                  long leaseTtlMs, boolean force);

    /** 已过期（超过宽限期）的 {@code ACTIVE} 租约。 */
    List<ShardLease> expiredActive(long nowMs, long graceMs, int limit);

    /** 某节点持有的 {@code ACTIVE} / {@code MIGRATING} 租约。 */
    List<ShardLease> leasesOf(String nodeId);

    /**
     * 发布新承载方案时对齐租约。
     *
     * <p><b>只升不降</b>：方案里的代次低于库里已有代次时保留库里的值 ——
     * 否则一次「用旧方案重发」就能把已经推进的栅栏令牌退回去，旧主的迟到写立刻变成合法写。
     */
    void alignWithPlacement(String purpose, long snapshotVersion, List<GroupPlacement> placements,
                            long nowMs, long leaseTtlMs);
}
