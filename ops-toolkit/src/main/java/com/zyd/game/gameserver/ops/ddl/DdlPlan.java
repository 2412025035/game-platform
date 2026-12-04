package com.zyd.game.gameserver.ops.ddl;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * <b>一次批处理的执行计划</b>：实例 → 该实例上要处理的库（按名字升序）。
 *
 * <h2>为什么按实例分组</h2>
 * 一个实例上可能有几十个 {@code user_z*} 库。按实例分组后，报告能回答
 * 「哪个实例上的哪些库成功了」，而且执行顺序稳定（同一实例的库按名字升序，
 * 断点续跑时「剩余未执行」的列表不会因为遍历顺序变化而跳动）。
 *
 * <h2>为什么空计划必须被上层拒绝</h2>
 * 「匹配到 0 个库」与「库都建好了」在输出上长得一样。如果工具静默成功，
 * 运维会以为 DDL 已生效 —— 所以 {@link DdlBatchMain} 在计划为空时<b>直接失败</b>
 * （见 {@link #isEmpty()}）。
 *
 * <p><b>不可变</b>：构造后只读，可安全共享。
 */
public final class DdlPlan {

    private final Map<DdlInstance, List<String>> databasesByInstance;

    private final int databaseCount;

    private DdlPlan(Map<DdlInstance, List<String>> databasesByInstance, int databaseCount) {
        this.databasesByInstance = databasesByInstance;
        this.databaseCount = databaseCount;
    }

    /**
     * 建计划：同一实例下的库去重并按名字升序；实例按 {@link DdlInstance#displayName()} 升序。
     *
     * @param raw 实例 → 库名集合；{@code null} / 空表示空计划
     */
    public static DdlPlan of(Map<DdlInstance, ? extends Collection<String>> raw) {
        Map<DdlInstance, TreeSet<String>> collected = new LinkedHashMap<DdlInstance, TreeSet<String>>();
        if (raw != null) {
            for (Map.Entry<DdlInstance, ? extends Collection<String>> entry : raw.entrySet()) {
                if (entry.getKey() == null || entry.getValue() == null) {
                    continue;
                }
                TreeSet<String> names = collected.computeIfAbsent(entry.getKey(), key -> new TreeSet<String>());
                for (String database : entry.getValue()) {
                    if (database != null && !database.isBlank()) {
                        names.add(database.trim());
                    }
                }
            }
        }
        List<DdlInstance> instances = new ArrayList<DdlInstance>(collected.keySet());
        instances.sort((left, right) -> {
            int byName = left.displayName().compareTo(right.displayName());
            return byName != 0 ? byName : left.url().compareTo(right.url());
        });
        Map<DdlInstance, List<String>> ordered = new LinkedHashMap<DdlInstance, List<String>>();
        int total = 0;
        for (DdlInstance instance : instances) {
            List<String> names = new ArrayList<String>(collected.get(instance));
            if (names.isEmpty()) {
                continue;
            }
            ordered.put(instance, Collections.unmodifiableList(names));
            total += names.size();
        }
        return new DdlPlan(Collections.unmodifiableMap(ordered), total);
    }

    /** 空计划（什么都没匹配到）。 */
    public static DdlPlan empty() {
        return new DdlPlan(Collections.<DdlInstance, List<String>>emptyMap(), 0);
    }

    public boolean isEmpty() {
        return databaseCount == 0;
    }

    /** 实例数。 */
    public int instanceCount() {
        return databasesByInstance.size();
    }

    /** 库总数（所有实例相加）。 */
    public int databaseCount() {
        return databaseCount;
    }

    /** 按执行顺序排列的实例。 */
    public List<DdlInstance> instances() {
        return Collections.unmodifiableList(new ArrayList<DdlInstance>(databasesByInstance.keySet()));
    }

    /** 该实例上要处理的库（升序、只读）；实例不在计划里时返回空列表。 */
    public List<String> databasesOf(DdlInstance instance) {
        List<String> names = databasesByInstance.get(instance);
        return names == null ? Collections.<String>emptyList() : names;
    }

    /** 人可读的计划（不含口令）。 */
    public List<String> describe() {
        List<String> lines = new ArrayList<String>();
        lines.add("计划：实例 " + instanceCount() + " 个，库 " + databaseCount() + " 个");
        for (Map.Entry<DdlInstance, List<String>> entry : databasesByInstance.entrySet()) {
            lines.add("  " + entry.getKey().displayName() + "（user=" + entry.getKey().user() + "）："
                    + entry.getValue().size() + " 个库");
            for (String database : entry.getValue()) {
                lines.add("    - " + database);
            }
        }
        return lines;
    }

    @Override
    public String toString() {
        return "DdlPlan[instances=" + instanceCount() + ", databases=" + databaseCount + ']';
    }
}
