package com.zyd.game.misc.warzone.placement;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * 一次承载编排的<b>预览结果</b>：组到节点的映射 + 与上一版的变化 + 摘要，<b>尚未发布</b>。
 *
 * <p><b>为什么预览不带 {@code placementVersion}</b>：版本号由持久化侧分配（不是 JVM 计数器），
 * 预览阶段还不知道它是几。{@link #toSnapshot(long)} 是唯一合法的「加版本」入口 ——
 * 让调用方各自拼一遍，就会出现「预览时看到的摘要」与「发布后的摘要」不同，
 * 而这类差异只有在 GM 页面上显示「内容全变了」时才会被发现。
 *
 * <p><b>并发</b>：不可变，可跨线程共享。
 *
 * @param purpose         用途
 * @param snapshotVersion 绑定的战区快照版本
 * @param policyVersion   计算所依据的策略版本
 * @param placements      每个逻辑战区的归属（按 groupIndex 升序、不可变）
 * @param diff            与上一版承载方案的变化（首次发布时全部为新增）
 * @param digest          内容摘要
 */
public record PlacementPlan(String purpose, long snapshotVersion, long policyVersion,
                            List<GroupPlacement> placements, PlacementDiff diff, String digest) {

    public PlacementPlan {
        Objects.requireNonNull(purpose, "purpose");
        Objects.requireNonNull(placements, "placements");
        Objects.requireNonNull(diff, "diff");
        Objects.requireNonNull(digest, "digest");
        if (snapshotVersion <= 0) {
            throw new IllegalArgumentException("snapshotVersion 必须为正：" + snapshotVersion);
        }
        if (policyVersion <= 0) {
            throw new IllegalArgumentException("policyVersion 必须为正：" + policyVersion);
        }
        List<GroupPlacement> sorted = new ArrayList<>(placements);
        sorted.sort((a, b) -> Integer.compare(a.groupIndex(), b.groupIndex()));
        int previousGroup = -1;
        for (GroupPlacement placement : sorted) {
            Objects.requireNonNull(placement, "placements 元素");
            if (placement.groupIndex() == previousGroup) {
                throw new IllegalArgumentException("承载预览里 groupIndex=" + placement.groupIndex()
                        + " 出现了两次");
            }
            previousGroup = placement.groupIndex();
        }
        placements = List.copyOf(sorted);
    }

    /**
     * 用给定归属重建一份预览（<b>摘要与差异在这里重算，调用方不得自己拼</b>）。
     *
     * <p>用途：故障接管 / 手工切主 / GM 局部微调 —— 它们只改「某一组落在哪台」，而摘要与差异
     * 必须与计算器算出的口径完全一致。让调用方各自拼一遍，就会出现「页面上看到的差异」
     * 与「发布记录里记的差异」两套算法。
     *
     * @param previous 上一份承载方案（用于算差异与代次比较）；首次发布传 {@code null}
     */
    public static PlacementPlan rebuild(String purpose, long snapshotVersion, long policyVersion,
                                        List<GroupPlacement> placements, PlacementSnapshot previous) {
        java.util.Objects.requireNonNull(purpose, "purpose");
        java.util.Objects.requireNonNull(placements, "placements");
        List<GroupPlacement> sorted = new ArrayList<>(placements);
        sorted.sort((a, b) -> Integer.compare(a.groupIndex(), b.groupIndex()));
        String digest = PlacementDigest.of(purpose, snapshotVersion, policyVersion, sorted);
        PlacementDiff diff = PlacementDiff.between(previous, purpose, snapshotVersion, sorted);
        return new PlacementPlan(purpose, snapshotVersion, policyVersion, sorted, diff, digest);
    }

    /**
     * 赋予发布版本号，得到待持久化的快照。
     *
     * @param placementVersion 由持久化侧分配的版本号（必须为正）
     */
    public PlacementSnapshot toSnapshot(long placementVersion) {
        return new PlacementSnapshot(purpose, snapshotVersion, placementVersion, policyVersion, placements, digest);
    }

    /** 某个逻辑战区的归属。 */
    public Optional<GroupPlacement> placementOf(int groupIndex) {
        for (GroupPlacement placement : placements) {
            if (placement.groupIndex() == groupIndex) {
                return Optional.of(placement);
            }
        }
        return Optional.empty();
    }

    /** 承载了多少个逻辑战区。 */
    public int groupCount() {
        return placements.size();
    }
}
