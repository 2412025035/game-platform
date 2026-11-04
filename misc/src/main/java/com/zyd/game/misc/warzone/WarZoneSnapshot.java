package com.zyd.game.misc.warzone;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * <b>已发布</b>的战区结果：不可变、带版本身份、带生效区间、带摘要。
 *
 * <p><b>为什么不可变</b>：改安排 = 发布新版本。允许原地修改会让「昨天查到的结果」和
 * 「今天查同一版本的结果」不同，而两者都自称是同一个 {@code snapshotVersion}。
 *
 * <p><b>生效区间是左闭右开</b>（{@code [effectiveFromMs, effectiveToMs)}），
 * {@code effectiveToMs = -1} 表示「直到下一个版本」。同一 purpose、同一时刻
 * <b>最多一个</b>版本可用 —— 这条由发布侧（仓储）保证，本类型只表达。
 *
 * @param purpose          用途
 * @param periodKey        周期（例如 {@code 2026-11-03}）；<b>必须与成员里 {@link WarZoneRef} 的一致</b>，
 *                         否则「按周期查」与「按成员查」会给出两套说法
 * @param snapshotVersion  版本号（每个 purpose 单调递增，由<b>持久化侧</b>分配，不是 JVM 计数器）
 * @param directoryVersion 计算所依据的目录版本（进摘要，用于事后复核）
 * @param ruleVersion      计算所依据的规则版本
 * @param effectiveFromMs  生效起点（含）
 * @param effectiveToMs    生效终点（不含）；{@code -1} = 直到下一个版本
 * @param warZones         战区列表（按 groupIndex 升序、不可变）
 * @param digest           内容摘要（见 {@link WarZoneDigest}）
 */
public record WarZoneSnapshot(String purpose, String periodKey, long snapshotVersion, long directoryVersion,
                              long ruleVersion, long effectiveFromMs, long effectiveToMs,
                              List<WarZone> warZones, String digest) {

    public WarZoneSnapshot {
        Objects.requireNonNull(purpose, "purpose");
        Objects.requireNonNull(periodKey, "periodKey");
        Objects.requireNonNull(warZones, "warZones");
        Objects.requireNonNull(digest, "digest");
        if (snapshotVersion <= 0) {
            throw new IllegalArgumentException("snapshotVersion 必须为正：" + snapshotVersion);
        }
        if (effectiveToMs != -1 && effectiveToMs <= effectiveFromMs) {
            throw new IllegalArgumentException("生效区间必须非空：from=" + effectiveFromMs + " to=" + effectiveToMs);
        }
        List<WarZone> sorted = new ArrayList<>(warZones);
        sorted.sort((a, b) -> Integer.compare(a.ref().groupIndex(), b.ref().groupIndex()));

        // 不变量：同一 purpose 下，每个 zoneId 恰好出现一次（被排除的服不在任何战区里，
        // 它们的排除原因留在发布时的预览里）。
        java.util.Set<Integer> seen = new java.util.HashSet<>();
        for (WarZone warZone : sorted) {
            if (!warZone.ref().purpose().equals(purpose)) {
                throw new IllegalArgumentException("战区 " + warZone.ref() + " 的用途与快照不一致：快照 purpose=" + purpose);
            }
            if (!warZone.ref().periodKey().equals(periodKey)) {
                throw new IllegalArgumentException("战区 " + warZone.ref() + " 的周期与快照不一致：快照 periodKey="
                        + periodKey);
            }
            for (int zoneId : warZone.zoneIds()) {
                if (!seen.add(zoneId)) {
                    throw new IllegalArgumentException("快照里 zoneId=" + zoneId + " 出现在多个战区（purpose="
                            + purpose + " version=" + snapshotVersion + "）");
                }
            }
        }
        warZones = List.copyOf(sorted);
    }

    /**
     * 由预览结果构造待发布快照：<b>摘要在这里算，调用方不得自己拼</b>。
     *
     * <p>为什么用工厂而不是让发布侧手搓：摘要的规范文本与「哪些字段参与」是同一份契约，
     * 手搓就会出现「预览的摘要」与「发布后的摘要」不同 —— 于是 GM 的差异预览永远显示「内容全变了」，
     * 而这个错误不会让任何一条链路报错。
     *
     * @param plan            预览结果
     * @param snapshotVersion 版本号（由持久化侧分配后传入，必须为正）
     * @param effectiveFromMs 生效起点（含）
     * @param effectiveToMs   生效终点（不含）；{@code -1} = 直到下一个版本
     */
    public static WarZoneSnapshot of(PartitionPlan plan, long snapshotVersion, long effectiveFromMs,
                                     long effectiveToMs) {
        List<WarZone> warZones = plan.toWarZones();
        return new WarZoneSnapshot(plan.purpose(), plan.periodKey(), snapshotVersion, plan.directoryVersion(),
                plan.ruleVersion(), effectiveFromMs, effectiveToMs, warZones, plan.digest());
    }

    /**
     * 用本快照的字段重算摘要并与 {@link #digest()} 比对。
     *
     * <p>用途是「持久化回来的快照是否被改过」与「消费方加载的摘要是否与发布侧一致」——
     * 任务书 §8.5 要求摘要不符时报 NOT_READY 而不是默默用旧数据，判据就在这里。
     *
     * @return 一致返回 true；被改过（含成员顺序被改成无法还原的形态）返回 false
     */
    public boolean digestMatches() {
        return WarZoneDigest.ofWarZones(purpose, periodKey, directoryVersion, ruleVersion, warZones).equals(digest);
    }

    /** 该时刻是否落在本版本的生效区间内。 */
    public boolean effectiveAt(long atMs) {
        if (atMs < effectiveFromMs) {
            return false;
        }
        return effectiveToMs == -1 || atMs < effectiveToMs;
    }

    /**
     * 反向索引：某个 zoneId 属于哪个战区。
     *
     * @return 战区身份；该服不在任何战区（被排除）时返回 {@code null} ——
     *         这里返回 null 而不是抛，因为「被排除」是<b>合法结果</b>（预览里有原因），
     *         与「目录里没有这个服」是两件事
     */
    public WarZoneRef warZoneOf(int zoneId) {
        for (WarZone warZone : warZones) {
            if (warZone.zoneIds().contains(zoneId)) {
                return warZone.ref();
            }
        }
        return null;
    }

    /** 某个战区的成员；不存在时返回 {@code null}（同上：合法结果）。 */
    public WarZone warZone(WarZoneRef ref) {
        for (WarZone warZone : warZones) {
            if (warZone.ref().equals(ref)) {
                return warZone;
            }
        }
        return null;
    }
}