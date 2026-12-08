package com.zyd.game.misc.warzone.placement;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * <b>已发布</b>的承载方案：不可变、带版本身份、带摘要。
 *
 * <p><b>已发布与预览为什么是两个类型</b>：预览（{@link PlacementPlan}）回答「如果这样排会怎样」，
 * 它含差异说明、没有发布版本号；已发布快照是持久化侧存下来的<b>结论</b>，
 * 它必须能被重算摘要校验（{@link #digestMatches()}），因为「库里那一行被改过」只能靠重算发现。
 *
 * <p><b>两个版本号的含义不同，不要混用</b>：
 * <ul>
 *   <li>{@code snapshotVersion} —— 绑定的战区快照版本（内层分片），同一期恒定；</li>
 *   <li>{@code placementVersion} —— 承载方案的发布序号，扩缩容 / 切主时递增。</li>
 * </ul>
 *
 * <p><b>并发</b>：不可变，可跨线程共享。
 *
 * @param purpose          用途
 * @param snapshotVersion  绑定的战区快照版本（必须为正）
 * @param placementVersion 承载方案版本（必须为正，由持久化侧分配）
 * @param policyVersion    计算所依据的策略版本（必须为正）
 * @param placements       每个逻辑战区的归属（按 groupIndex 升序、不可变）
 * @param digest           内容摘要（见 {@link PlacementDigest}）
 */
public record PlacementSnapshot(String purpose, long snapshotVersion, long placementVersion, long policyVersion,
                                List<GroupPlacement> placements, String digest) {

    public PlacementSnapshot {
        Objects.requireNonNull(purpose, "purpose");
        Objects.requireNonNull(placements, "placements");
        Objects.requireNonNull(digest, "digest");
        if (purpose.isBlank()) {
            throw new IllegalArgumentException("purpose 不能为空");
        }
        if (snapshotVersion <= 0) {
            throw new IllegalArgumentException("snapshotVersion 必须为正：" + snapshotVersion);
        }
        if (placementVersion <= 0) {
            throw new IllegalArgumentException("placementVersion 必须为正：" + placementVersion);
        }
        if (policyVersion <= 0) {
            throw new IllegalArgumentException("policyVersion 必须为正：" + policyVersion);
        }
        if (digest.isBlank()) {
            throw new IllegalArgumentException("digest 不能为空");
        }

        List<GroupPlacement> sorted = new ArrayList<>(placements);
        sorted.sort((a, b) -> Integer.compare(a.groupIndex(), b.groupIndex()));
        int previousGroup = -1;
        for (GroupPlacement placement : sorted) {
            Objects.requireNonNull(placement, "placements 元素");
            if (placement.groupIndex() == previousGroup) {
                throw new IllegalArgumentException("承载方案里 groupIndex=" + placement.groupIndex()
                        + " 出现了两次：同一逻辑战区只能有一个承载节点");
            }
            previousGroup = placement.groupIndex();
        }
        placements = List.copyOf(sorted);
    }

    /** 某个逻辑战区的归属；不存在时返回空（被排除的组是合法结果）。 */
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

    /**
     * 用本快照的字段重算摘要并与 {@link #digest()} 比对。
     *
     * <p>用途是「持久化回来的方案是否被改过」与「消费方加载的摘要是否与发布侧一致」。
     *
     * @return 一致返回 true；被改过返回 false
     */
    public boolean digestMatches() {
        return PlacementDigest.of(purpose, snapshotVersion, policyVersion, placements).equals(digest);
    }
}
