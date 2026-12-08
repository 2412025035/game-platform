package com.zyd.game.misc.warzone.placement;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;

/**
 * 两份承载方案之间的<b>变化说明</b>：新增 / 移除 / 换节点 / 代次提升。
 *
 * <p><b>为什么要区分「换节点」与「代次提升」</b>：两者的运维含义不同 ——
 * 换节点是一次数据搬迁（要么换期，要么走 Stop-Flush-Fence-Load），
 * 而代次提升可能只是同一个节点在租约丢失后重新取得该组（无需搬数据，但必须让旧主的写失效）。
 * 把它们折成一句「有变化」，会让运维无法判断这次发布要不要停机。
 *
 * <p><b>为什么差异是领域对象而不是 GM 页面自己算</b>：页面算的差异与发布记录里记的差异
 * 一旦用两套算法，事后追责时唯一能看的东西就不可信了。
 *
 * <p><b>并发</b>：不可变；{@link #between} 无状态。
 *
 * @param purpose           用途
 * @param snapshotVersion   新方案的战区快照版本
 * @param addedGroups       新增承载的组号（升序）
 * @param removedGroups     不再承载的组号（升序）
 * @param moves             换节点的组（按组号升序）
 * @param epochBumpedGroups 节点未变但代次提升的组号（升序）
 */
public record PlacementDiff(String purpose, long snapshotVersion, List<Integer> addedGroups,
                            List<Integer> removedGroups, List<GroupMove> moves,
                            List<Integer> epochBumpedGroups) {

    public PlacementDiff {
        Objects.requireNonNull(purpose, "purpose");
        addedGroups = List.copyOf(addedGroups);
        removedGroups = List.copyOf(removedGroups);
        moves = List.copyOf(moves);
        epochBumpedGroups = List.copyOf(epochBumpedGroups);
    }

    /** 一次换节点：某个组从一台节点搬到另一台。 */
    public record GroupMove(int groupIndex, String fromNodeId, String toNodeId) {

        public GroupMove {
            Objects.requireNonNull(fromNodeId, "fromNodeId");
            Objects.requireNonNull(toNodeId, "toNodeId");
        }
    }

    /**
     * 计算「从 {@code older}（可为 {@code null}，表示首次发布）到新方案」的变化。
     *
     * @param older           上一份承载快照；{@code null} = 首次发布
     * @param purpose         新方案用途
     * @param snapshotVersion 新方案绑定的战区快照版本
     * @param placements      新方案的归属列表
     * @throws IllegalArgumentException 两份方案的用途或战区版本不同（跨期比较没有意义）
     */
    public static PlacementDiff between(PlacementSnapshot older, String purpose, long snapshotVersion,
                                        List<GroupPlacement> placements) {
        Objects.requireNonNull(purpose, "purpose");
        Objects.requireNonNull(placements, "placements");
        if (older != null) {
            if (!older.purpose().equals(purpose)) {
                throw new IllegalArgumentException("不能比较不同用途的承载方案：older.purpose="
                        + older.purpose() + "，newer.purpose=" + purpose);
            }
            if (older.snapshotVersion() != snapshotVersion) {
                throw new IllegalArgumentException("不能比较不同战区版本的承载方案：older.snapshotVersion="
                        + older.snapshotVersion() + "，newer.snapshotVersion=" + snapshotVersion);
            }
        }

        Map<Integer, GroupPlacement> before = new LinkedHashMap<>();
        if (older != null) {
            for (GroupPlacement placement : older.placements()) {
                before.put(placement.groupIndex(), placement);
            }
        }

        TreeSet<Integer> added = new TreeSet<>();
        TreeSet<Integer> epochBumped = new TreeSet<>();
        List<GroupMove> moves = new ArrayList<>();
        TreeSet<Integer> nowGroups = new TreeSet<>();
        for (GroupPlacement placement : placements) {
            nowGroups.add(placement.groupIndex());
            GroupPlacement previous = before.get(placement.groupIndex());
            if (previous == null) {
                added.add(placement.groupIndex());
            } else if (!previous.ownerNodeId().equals(placement.ownerNodeId())) {
                moves.add(new GroupMove(placement.groupIndex(), previous.ownerNodeId(), placement.ownerNodeId()));
            } else if (previous.ownerEpoch() != placement.ownerEpoch()) {
                epochBumped.add(placement.groupIndex());
            }
        }
        TreeSet<Integer> removed = new TreeSet<>();
        for (int groupIndex : before.keySet()) {
            if (!nowGroups.contains(groupIndex)) {
                removed.add(groupIndex);
            }
        }
        moves.sort((a, b) -> Integer.compare(a.groupIndex(), b.groupIndex()));
        return new PlacementDiff(purpose, snapshotVersion, new ArrayList<>(added), new ArrayList<>(removed), moves,
                new ArrayList<>(epochBumped));
    }

    /** 两份方案完全相同（归属与代次逐条一致）。 */
    public boolean empty() {
        return addedGroups.isEmpty() && removedGroups.isEmpty() && moves.isEmpty() && epochBumpedGroups.isEmpty();
    }

    /** 是否包含需要搬迁数据的换节点（代次提升不算）。 */
    public boolean requiresDataHandoff() {
        return !moves.isEmpty();
    }

    /**
     * 人可读的摘要（写进发布记录、GM 页面与排查日志）。数量为 0 的类别不打印。
     */
    public String summary() {
        if (empty()) {
            return "用途 " + purpose + " 战区版本 " + snapshotVersion + "：承载归属无变化";
        }
        StringBuilder text = new StringBuilder("用途 ").append(purpose).append(" 战区版本 ")
                .append(snapshotVersion).append("：");
        if (!addedGroups.isEmpty()) {
            text.append("新增组 ").append(addedGroups).append("；");
        }
        if (!removedGroups.isEmpty()) {
            text.append("移除组 ").append(removedGroups).append("；");
        }
        if (!moves.isEmpty()) {
            text.append("换节点 ").append(moves.size()).append(" 个：");
            for (int i = 0; i < moves.size(); i++) {
                GroupMove move = moves.get(i);
                if (i > 0) {
                    text.append('，');
                }
                text.append("第 ").append(move.groupIndex()).append(" 组 ").append(move.fromNodeId())
                        .append(" → ").append(move.toNodeId());
            }
            text.append('；');
        }
        if (!epochBumpedGroups.isEmpty()) {
            text.append("代次提升的组 ").append(epochBumpedGroups).append('；');
        }
        text.setLength(text.length() - 1);
        return text.toString();
    }
}
