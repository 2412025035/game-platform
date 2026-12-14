package com.zyd.game.misc.warzone;

import java.util.List;
import java.util.Objects;
import java.util.Set;

import com.zyd.game.misc.zone.ZoneStatus;

/**
 * 一条分区规则：<b>纯数据 + 纯计算</b>，不含时间来源、不含存储。
 *
 * <p><b>四种策略</b>（前两种是 2026-11-03 第一版，后两种是 2026-12-07 跨服分片设计补的）：
 * <ul>
 *   <li>{@link ExplicitList} —— 管理员显式给名单。校验最严（未知服 / 重复 / 遗漏 / 拆合服单元）；</li>
 *   <li>{@link OpenTimeGrouped} —— 按开服时间排序后按组大小切。排序键 {@code (openTimeMs, zoneId)}，
 *       并列时用 zoneId 兜底，保证任何进程算出的顺序一致；</li>
 *   <li>{@link ZoneRangeGrouped} —— 按 zoneId 区间显式切分（例如 1~10 服、11~20 服）。
 *       组号等于区间在列表里的下标；跨区间边界的合服单元直接拒绝，不静默切开；</li>
 *   <li>{@link SingletonGlobal} —— 全服只有一个逻辑战区（组号恒为 0）。这是全服唯一权威核心服的
 *       输入形态：所有人进同一个域，再由承载分片把它钉到唯一节点上。</li>
 * </ul>
 *
 * <p><b>为什么是 sealed</b>：新增策略时必须有人显式处理「筛选 / 排序 / 校验」三段，
 * 编译器会逼着他去看其余实现（计算器用的是穷尽 switch，漏一个直接编译失败）。
 * 开放接口会让新策略绕过校验，而绕过校验的策略会发布出错误划分。
 */
public sealed interface WarZoneRule {

    /** 该规则是否允许拆开合服单元；默认拒绝（{@code MERGE_UNIT_SPLIT}）。 */
    default boolean allowsMergeUnitSplit() {
        return false;
    }

    /** 用途（配置数据，例如 {@code ranking}）。 */
    String purpose();

    /** 周期标识（例如 {@code 2026-11-03}）。 */
    String periodKey();

    /** 规则版本（进 {@code digest}；同一份规则改了内容必须换版本号）。 */
    long ruleVersion();

    /**
     * 显式名单策略：管理员直接给分组。
     *
     * @param allowMergeUnitSplit {@code false}（默认）= 同一合服单元的服必须在同一组，拆开即拒绝；
     *                            {@code true} = 允许拆开（仅当该用途确认不共享写入时使用）
     * @param groups 每个元素是一组 zoneId；组内顺序不影响结果（计算时会排序）
     */
    record ExplicitList(String purpose, String periodKey, long ruleVersion, boolean allowMergeUnitSplit,
                        List<List<Integer>> groups)
            implements WarZoneRule {

        @Override
        public boolean allowsMergeUnitSplit() {
            return allowMergeUnitSplit;
        }

        /** 默认不拆合服单元。 */
        public ExplicitList(String purpose, String periodKey, long ruleVersion, List<List<Integer>> groups) {
            this(purpose, periodKey, ruleVersion, false, groups);
        }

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
     * @param remainderPolicy   末组不足时的处置（{@code REJECT} / {@code ACCEPT} / {@code DROP}，必填）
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

    /**
     * 按 zoneId 区间分组：每个区间产出一个逻辑战区，组号等于区间下标。
     *
     * <p><b>为什么要区间而不是「按排序切组」</b>：运营口中的「1~100 服」是<b>编号段</b>，
     * 不是「开服最早的 100 个服」。开服时间相近但编号不连续的服（合服后重新启用的老 id）
     * 在这两种口径下会落到不同组，而组错了不会报错，只会在活动里看到不该同组的人。
     *
     * <p><b>区间必须互不重叠</b>：重叠意味着同一个服同时属于两个区间，落到哪一组取决于遍历顺序。
     * 这类输入报 {@link ValidationCode#OVERLAPPING_RANGE}，不做「取第一个命中的区间」这种猜测。
     *
     * <p><b>不在任何区间内的服</b>：运行状态为 OPEN 时报 {@link ValidationCode#MISSING_ZONE}
     * （与显式名单同一条判据：漏覆盖必须可见）；其它状态记为排除清单并写明原因。
     *
     * @param ranges           区间列表，<b>顺序即组号</b>；不能为空
     * @param minOpenDays      最低开服天数（按 {@code basisMs} 计算，不按任务运行时刻）
     * @param includedStatuses 参与筛选的状态集合（空集合会被拒绝）
     * @param allowMergeUnitSplit {@code false}（默认）= 合服单元横跨区间边界即拒绝；
     *                            {@code true} = 允许拆开（仅当该用途确认不共享写入时使用）
     */
    record ZoneRangeGrouped(String purpose, String periodKey, long ruleVersion, List<ZoneIdRange> ranges,
                            int minOpenDays, Set<ZoneStatus> includedStatuses, boolean allowMergeUnitSplit)
            implements WarZoneRule {

        @Override
        public boolean allowsMergeUnitSplit() {
            return allowMergeUnitSplit;
        }

        /** 默认不拆合服单元。 */
        public ZoneRangeGrouped(String purpose, String periodKey, long ruleVersion, List<ZoneIdRange> ranges,
                                int minOpenDays, Set<ZoneStatus> includedStatuses) {
            this(purpose, periodKey, ruleVersion, ranges, minOpenDays, includedStatuses, false);
        }

        public ZoneRangeGrouped {
            Objects.requireNonNull(purpose, "purpose");
            Objects.requireNonNull(periodKey, "periodKey");
            Objects.requireNonNull(ranges, "ranges");
            Objects.requireNonNull(includedStatuses, "includedStatuses");
            if (ranges.isEmpty()) {
                throw new IllegalArgumentException("ranges 不能为空：区间策略至少要一个区间，"
                        + "全服同组请用 SingletonGlobal");
            }
            for (ZoneIdRange range : ranges) {
                Objects.requireNonNull(range, "ranges 元素");
            }
            if (minOpenDays < 0) {
                throw new IllegalArgumentException("minOpenDays 不能为负：" + minOpenDays);
            }
            if (includedStatuses.isEmpty()) {
                throw new IllegalArgumentException("includedStatuses 不能为空：那等于「一个服都不选」");
            }
            ranges = List.copyOf(ranges);
            includedStatuses = Set.copyOf(includedStatuses);
        }
    }

    /**
     * 全服唯一逻辑战区：所有符合条件的合服单元归入组号 0。
     *
     * <p><b>典型用途</b>：全服唯一权威核心服（全局拍卖、全服总榜、全局公会中心）。
     * 它与承载分片配合使用 —— 本规则只回答「哪些服在同一个域」，
     * 由承载策略把组 0 钉到唯一节点上。
     *
     * <p><b>为什么没有 groupSize / 区间</b>：这个规则的全部语义就是「不分组」。
     * 加参数会让调用方误以为它可以切分，而切分是另一个规则的事。
     *
     * @param includedStatuses    参与筛选的状态集合（空集合会被拒绝）
     * @param allowEmptyDirectory {@code true} = 一个合服单元都没选中时产出空划分（例如新服还没开）；
     *                            {@code false} = 报 {@link ValidationCode#EMPTY_GROUP}，
     *                            避免「匹配条件写错」被当成「本期没有服」静默通过
     */
    record SingletonGlobal(String purpose, String periodKey, long ruleVersion, Set<ZoneStatus> includedStatuses,
                           boolean allowEmptyDirectory) implements WarZoneRule {

        public SingletonGlobal {
            Objects.requireNonNull(purpose, "purpose");
            Objects.requireNonNull(periodKey, "periodKey");
            Objects.requireNonNull(includedStatuses, "includedStatuses");
            if (includedStatuses.isEmpty()) {
                throw new IllegalArgumentException("includedStatuses 不能为空：那等于「一个服都不选」");
            }
            includedStatuses = Set.copyOf(includedStatuses);
        }
    }
}