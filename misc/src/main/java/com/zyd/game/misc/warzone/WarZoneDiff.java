package com.zyd.game.misc.warzone;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;

/**
 * 两份划分之间的<b>变化说明</b>：新增 / 移除 / 换组，按 zoneId 升序。
 *
 * <p><b>为什么它是领域对象而不是展示层的事</b>：任务书 §8.4 要求「修改未生效安排时创建新修订并
 * 显式替代原安排，<b>记录差异和操作来源</b>」，§8.3 要求「预览仅产出结果和变化说明」。
 * 如果差异由 GM 页面自己算，那么「发布记录里记的差异」与「预览时看到的差异」就是两套算法 ——
 * 而差异恰恰是事后追责时唯一能看的东西。
 *
 * <p><b>为什么只比 zoneId 的归属，不比顺序</b>：组号变化是「换组」，组内顺序没有语义
 * （成员在快照里始终升序）。把顺序算进差异会让「同一份划分」显示出成百上千条变化。
 *
 * <p><b>新增/移除/换组三者的边界</b>：
 * <ul>
 *   <li>只在新版本里 → 新增（含「以前被排除、现在进入某个战区」）；</li>
 *   <li>只在旧版本里 → 移除（含「以前有战区、现在被排除」）；</li>
 *   <li>两边都有但组号不同 → 换组。</li>
 * </ul>
 * 两边都没有的服（一直都被排除）不出现在差异里 —— 它们没有变化。
 *
 * <p><b>并发</b>：不可变，可跨线程共享；{@link #between} 无状态。
 *
 * @param purpose      用途（两份划分必须同用途）
 * @param periodKey    新版本的周期
 * @param addedZones   新增的 zoneId（升序）
 * @param removedZones 移除的 zoneId（升序）
 * @param moves        换组的 zoneId（按 zoneId 升序）
 */
public record WarZoneDiff(String purpose, String periodKey, List<Integer> addedZones,
                          List<Integer> removedZones, List<ZoneMove> moves) {

    public WarZoneDiff {
        Objects.requireNonNull(purpose, "purpose");
        Objects.requireNonNull(periodKey, "periodKey");
        addedZones = List.copyOf(addedZones);
        removedZones = List.copyOf(removedZones);
        moves = List.copyOf(moves);
    }

    /**
     * 一次换组：{@code zoneId} 从 {@code from} 战区搬到 {@code to} 战区。
     *
     * @param from 旧战区身份；<b>非 null</b>（旧版本里一定有归属，否则它属于「新增」）
     */
    public record ZoneMove(int zoneId, WarZoneRef from, WarZoneRef to) {

        public ZoneMove {
            Objects.requireNonNull(from, "from");
            Objects.requireNonNull(to, "to");
        }
    }

    /**
     * 计算「从 {@code older} 到 {@code newer}」的变化。
     *
     * @throws IllegalArgumentException 两份划分用途不同（比较不同用途没有意义，
     *         而静默返回「全变了」会让人以为是内容问题）
     */
    public static WarZoneDiff between(WarZoneSnapshot older, WarZoneSnapshot newer) {
        Objects.requireNonNull(older, "older");
        Objects.requireNonNull(newer, "newer");
        if (!older.purpose().equals(newer.purpose())) {
            throw new IllegalArgumentException("不能比较不同用途的划分：older.purpose=" + older.purpose()
                    + "，newer.purpose=" + newer.purpose());
        }
        return between(older.purpose(), newer.periodKey(), index(older), index(newer));
    }

    /**
     * 计算「若发布 {@code plan}，相对当前生效的 {@code current} 会有什么变化」——
     * 这就是 GM 的「预览差异」。
     *
     * @throws IllegalArgumentException 用途不同
     */
    public static WarZoneDiff between(PartitionPlan plan, WarZoneSnapshot current) {
        Objects.requireNonNull(plan, "plan");
        Objects.requireNonNull(current, "current");
        if (!plan.purpose().equals(current.purpose())) {
            throw new IllegalArgumentException("不能比较不同用途的划分：plan.purpose=" + plan.purpose()
                    + "，current.purpose=" + current.purpose());
        }
        Map<Integer, WarZoneRef> proposed = new HashMap<>();
        for (WarZone zone : plan.toWarZones()) {
            for (int zoneId : zone.zoneIds()) {
                proposed.put(zoneId, zone.ref());
            }
        }
        return between(plan.purpose(), plan.periodKey(), index(current), proposed);
    }

    private static Map<Integer, WarZoneRef> index(WarZoneSnapshot snapshot) {
        Map<Integer, WarZoneRef> index = new HashMap<>();
        for (WarZone zone : snapshot.warZones()) {
            for (int zoneId : zone.zoneIds()) {
                index.put(zoneId, zone.ref());
            }
        }
        return index;
    }

    private static WarZoneDiff between(String purpose, String periodKey, Map<Integer, WarZoneRef> older,
                                       Map<Integer, WarZoneRef> newer) {
        TreeSet<Integer> added = new TreeSet<>();
        TreeSet<Integer> removed = new TreeSet<>();
        List<ZoneMove> moves = new ArrayList<>();
        for (Map.Entry<Integer, WarZoneRef> entry : newer.entrySet()) {
            WarZoneRef before = older.get(entry.getKey());
            if (before == null) {
                added.add(entry.getKey());
            } else if (before.groupIndex() != entry.getValue().groupIndex()) {
                moves.add(new ZoneMove(entry.getKey(), before, entry.getValue()));
            }
        }
        for (int zoneId : older.keySet()) {
            if (!newer.containsKey(zoneId)) {
                removed.add(zoneId);
            }
        }
        moves.sort((a, b) -> Integer.compare(a.zoneId(), b.zoneId()));
        return new WarZoneDiff(purpose, periodKey, new ArrayList<>(added), new ArrayList<>(removed), moves);
    }

    /** 两份划分完全相同（成员归属逐条一致）。 */
    public boolean empty() {
        return addedZones.isEmpty() && removedZones.isEmpty() && moves.isEmpty();
    }

    /**
     * 人可读的摘要（写进发布记录、GM 页面与排查日志）。
     *
     * <p>数量为 0 的类别不打印 —— 「新增 0 个」这种行只会让真正的变化被淹没。
     */
    public String summary() {
        if (empty()) {
            return "用途 " + purpose + " 周期 " + periodKey + "：成员归属无变化";
        }
        StringBuilder text = new StringBuilder("用途 ").append(purpose).append(" 周期 ").append(periodKey).append("：");
        if (!addedZones.isEmpty()) {
            text.append("新增 ").append(addedZones.size()).append(" 个 ").append(addedZones).append("；");
        }
        if (!removedZones.isEmpty()) {
            text.append("移除 ").append(removedZones.size()).append(" 个 ").append(removedZones).append("；");
        }
        if (!moves.isEmpty()) {
            text.append("换组 ").append(moves.size()).append(" 个：");
            for (int i = 0; i < moves.size(); i++) {
                ZoneMove move = moves.get(i);
                if (i > 0) {
                    text.append('，');
                }
                text.append(move.zoneId()).append(" 第 ").append(move.from().groupIndex())
                        .append(" 组 → 第 ").append(move.to().groupIndex()).append(" 组");
            }
            text.append('；');
        }
        text.setLength(text.length() - 1);
        return text.toString();
    }
}