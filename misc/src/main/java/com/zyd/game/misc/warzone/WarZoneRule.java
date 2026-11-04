package com.zyd.game.misc.warzone;

import java.util.List;
import java.util.Objects;
import java.util.Set;

import com.zyd.game.misc.zone.ZoneStatus;

/**
 * 一条分区规则：<b>纯数据 + 纯计算</b>，不含时间来源、不含存储。
 *
 * <p><b>两种策略</b>（任务书 §8.3 第一版只做这两种）：
 * <ul>
 *   <li>{@link ExplicitList} —— 管理员显式给名单。校验最严（未知服 / 重复 / 遗漏 / 拆合服单元）；</li>
 *   <li>{@link OpenTimeGrouped} —— 按开服时间排序后按组大小切。排序键 {@code (openTimeMs, zoneId)}，
 *       并列时用 zoneId 兜底，保证任何进程算出的顺序一致。</li>
 * </ul>
 *
 * <p><b>为什么是 sealed</b>：新增策略时必须有人显式处理「筛选 / 排序 / 校验」三段，
 * 编译器会逼着他去看那两个实现。开放接口会让新策略绕过校验，而绕过校验的策略会发布出错误划分。
 */
public sealed interface WarZoneRule {

    /** 用途（配置数据，例如 {@code ranking}）。 */
    String purpose();

    /** 周期标识（例如 {@code 2026-11-03}）。 */
    String periodKey();

    /** 规则版本（进 {@code digest}；同一份规则改了内容必须换版本号）。 */
    long ruleVersion();

    /**
     * 显式名单策略：管理员直接给分组。
     *
     * @param groups 每个元素是一组 zoneId；组内顺序不影响结果（计算时会排序）
     */
    record ExplicitList(String purpose, String periodKey, long ruleVersion, List<List<Integer>> groups)
            implements WarZoneRule {

        public ExplicitList {
            Objects.requireNonNull(purpose, "purpose");
            Objects.requireNonNull(periodKey, "periodKey");
            Objects.requireNonNull(groups, "groups");
            List<List<Integer>> copy = new java.util.ArrayList<>(groups.size());
            for (List<Integer> group : groups) {
                Objects.requireNonNull(group, "groups 元素");
                copy.add(List.copyOf(group));
            }
            groups = List.copyOf(copy);
        }
    }

    /**
     * 按开服时间分组策略。
     *
     * @param groupSize         每组的目标服数（必须为正）
     * @param minOpenDays       最低开服天数（按 {@code basisMs} 计算，<b>不按任务运行时刻</b>）
     * @param remainderPolicy   末组不足时的处置（默认 {@link RemainderPolicy#REJECT}）
     * @param includedStatuses  参与筛选的状态集合（空集合会被拒绝：那等于「一个服都不选」）
     */
    record OpenTimeGrouped(String purpose, String periodKey, long ruleVersion, int groupSize, int minOpenDays,
                           RemainderPolicy remainderPolicy, Set<ZoneStatus> includedStatuses)
            implements WarZoneRule {

        public OpenTimeGrouped {
            Objects.requireNonNull(purpose, "purpose");
            Objects.requireNonNull(periodKey, "periodKey");
            Objects.requireNonNull(remainderPolicy, "remainderPolicy");
            Objects.requireNonNull(includedStatuses, "includedStatuses");
            if (groupSize <= 0) {
                throw new IllegalArgumentException("groupSize 必须为正：" + groupSize);
            }
            if (minOpenDays < 0) {
                throw new IllegalArgumentException("minOpenDays 不能为负：" + minOpenDays);
            }
            if (includedStatuses.isEmpty()) {
                throw new IllegalArgumentException("includedStatuses 不能为空：那等于「一个服都不选」，"
                        + "应当由调用方决定是否发布空划分");
            }
            includedStatuses = Set.copyOf(includedStatuses);
        }
    }
}