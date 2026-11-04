package com.zyd.game.misc.warzone.sync;

import java.util.Optional;

import com.zyd.game.misc.warzone.WarZoneSnapshot;

/**
 * 已发布快照的<b>来源</b>：进程内查询实现、gRPC 客户端、或一个固定的快照列表。
 *
 * <p><b>为什么需要 {@link #latest} 而不是复用 {@code snapshotFor(atMs)}</b>：
 * 「预加载未来版本」要拿到<b>还没生效</b>的那一份（任务书 §8.5）。按时刻查在版本生效前
 * 只会返回旧的、甚至什么都返回不了 —— 拿它做刷新，节点永远比发布晚一个周期。
 *
 * <p><b>失败语义</b>：本接口只有两种结果 —— 有（{@code Optional.of}）与没有
 * （{@code Optional.empty}）。<b>传输故障必须抛</b>，不能折成空：
 * 折成空之后调用方会把它当成「还没发布」并继续用旧数据，而真实原因是「连不上」，
 * 两者的处置完全不同（前者等，后者告警）。
 * {@link WarZoneSync#pull} 会把异常转成 {@link SyncReport.Outcome#FAILED} 并保留类名与消息。
 *
 * <p><b>并发</b>：实现必须线程安全 —— 刷新线程与业务线程会同时用它。
 */
public interface WarZoneSnapshotSource {

    /**
     * 该用途的<b>最新版本</b>（不管是否已经生效）。
     *
     * @return 从未发布过时返回空；<b>传输故障抛异常</b>（见类型注释）
     */
    Optional<WarZoneSnapshot> latest(String purpose);

    /**
     * 指定版本（跨服 / 延迟启动的活动按固定版本启动时用）。
     *
     * @return 该版本不存在时返回空（调用方不得退化成「用最新版本」）
     */
    Optional<WarZoneSnapshot> version(String purpose, long snapshotVersion);
}
