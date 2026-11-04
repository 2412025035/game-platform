package com.zyd.game.misc.consumer;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import com.zyd.game.misc.warzone.WarZone;
import com.zyd.game.misc.warzone.WarZoneQuery;
import com.zyd.game.misc.warzone.WarZoneRef;
import com.zyd.game.misc.warzone.WarZoneSnapshot;

/**
 * 跨服视角：<b>按固定快照得到成员，业务路由显式携带所用版本</b>。
 *
 * <p><b>为什么版本必须跟着路由走</b>：跨服进程可能同时服务两个活动实例，
 * 而这两个实例各自钉了不同版本（一个按周一开局、一个按周四开局）。
 * 「当前版本」这个词在这里没有意义 —— 只有「这条消息用的是哪个版本」。
 * 所以 {@link #route(int)} 的返回值里带版本号，{@link #verifyVersion(long)} 用来拒绝错版本的消息。
 *
 * <p><b>版本不符时拒绝而不是自动跟随</b>：自动跟随会让「上半场按 A 版本匹配、下半场按 B 版本发奖」
 * 变得可能，而两边都不会报错。任务书 §8.5：「版本不符明确拒绝或按固定版本处理」。
 *
 * <p><b>并发</b>：构造后不可变，可跨线程共享。
 */
public final class CrossServerWarZoneView {

    private final WarZoneSnapshot snapshot;

    /**
     * @param query           数据来源（只在构造时用一次）
     * @param purpose         用途
     * @param snapshotVersion 要钉死的版本号
     * @throws IllegalStateException 该版本不存在（不能退化成「用最新版本」——
     *         那会让「按版本启动」变成「按当前启动」）
     */
    public CrossServerWarZoneView(WarZoneQuery query, String purpose, long snapshotVersion) {
        Objects.requireNonNull(query, "query");
        Objects.requireNonNull(purpose, "purpose");
        this.snapshot = query.versionFor(purpose, snapshotVersion).orElseThrow(() -> new IllegalStateException(
                "用途 " + purpose + " 的版本 " + snapshotVersion + " 不存在：跨服不能退化成「用最新版本」，"
                        + "否则按版本启动会变成按当前启动"));
    }

    /** 钉死的版本号。 */
    public long snapshotVersion() {
        return snapshot.snapshotVersion();
    }

    /** 钉死版本的摘要（跨进程比对用；不符就是两侧数据不同，见任务书 §8.5）。 */
    public String digest() {
        return snapshot.digest();
    }

    /** 全部成员 zoneId（升序）。 */
    public List<Integer> members() {
        List<Integer> all = new ArrayList<>();
        for (WarZone warZone : snapshot.warZones()) {
            all.addAll(warZone.zoneIds());
        }
        all.sort(Integer::compare);
        return all;
    }

    /** 某个战区的成员；不存在时返回空列表（跨服按战区广播时「没有成员」是合法结果）。 */
    public List<Integer> membersOf(WarZoneRef ref) {
        WarZone warZone = snapshot.warZone(ref);
        return warZone == null ? List.of() : warZone.zoneIds();
    }

    /**
     * 路由：某个服该去哪个战区，<b>连同所用版本一起返回</b>。
     *
     * @return 路由结果；该服被排除时 {@code ref} 为 {@code null}（调用方必须显式处理「无归属」）
     */
    public Route route(int zoneId) {
        return new Route(snapshot.snapshotVersion(), snapshot.warZoneOf(zoneId));
    }

    /**
     * 校验一条消息携带的版本与本视图是否一致。
     *
     * @throws IllegalStateException 不一致（带上两个版本号，便于定位是哪一侧拿错了）
     */
    public void verifyVersion(long messageSnapshotVersion) {
        if (messageSnapshotVersion != snapshot.snapshotVersion()) {
            throw new IllegalStateException("版本不符：消息带 " + messageSnapshotVersion
                    + "，本视图钉死 " + snapshot.snapshotVersion()
                    + "（跨服不能自动跟随新版本，否则同一活动会跨版本）");
        }
    }

    /**
     * 一条路由结果：<b>版本 + 战区</b>。
     *
     * @param snapshotVersion 计算这条路由所用的版本（业务侧必须原样带回去，见 §8.5）
     * @param ref             战区身份；{@code null} = 该服被排除
     */
    public record Route(long snapshotVersion, WarZoneRef ref) {
    }
}