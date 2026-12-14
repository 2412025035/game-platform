package com.zyd.game.misc.warzone;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import com.zyd.game.misc.zone.ZoneDefinition;
import com.zyd.game.misc.zone.ZoneDirectorySnapshot;

/**
 * 战区划分的<b>纯计算</b>：目录快照 + 规则 + 基准时间 → 预览（{@link PartitionPlan}）。
 *
 * <h2>统一流水线（四种策略共用，顺序不能变）</h2>
 * <pre>
 * 按合服映射归一（以 resourceId 为单位） → 筛选（状态 / 最低开服天数）
 *   → 分组（显式名单 / 开服时间排序 + 组大小 / 编号区间 / 全服唯一域）
 *   → 校验（未知/重复/遗漏/拆单元/隔离/组大小/空组/基准时间/区间重叠）
 *   → 预览
 * </pre>
 *
 * <p><b>为什么以「合服单元」为单位而不是「区服」</b>：合服之后同一单元共享数据，
 * 拆到两个战区等于两边同时写。把单元当成原子成员之后，「拆单元」这类错误<b>算不出来</b>
 * （而不是「算出来再拒绝」）—— 后者依赖校验写得全，前者依赖类型设计。
 *
 * <p><b>排序键 {@code (openTimeMs, zoneId)}</b>：开服时间并列时用 zoneId 兜底。
 * 不兜底的话，两个进程对同一批服可能给出不同分组，而两边都「符合规则」。
 * 单元的开服时间取<b>单元内最早</b>的那个（合服后以老服为准），zoneId 取代表服（最小）。
 *
 * <p><b>基准时间</b>：开服天数按 {@code basisMs} 算，不按任务运行时刻。
 * 提前一天准备时，用运行时刻会把「活动开始时已满足开服天数」的服错误排除（任务书 §8.4）。
 *
 * <p><b>并发</b>：无状态（只有静态方法，没有字段），可被任意线程同时调用。
 */
public final class WarZonePartitionCalculator {

    private static final long ONE_DAY_MS = 86_400_000L;

    private WarZonePartitionCalculator() {
    }

    /**
     * 计算一次划分（不发布、无副作用）。
     *
     * <p><b>策略分派是穷尽 switch</b>：{@link WarZoneRule} 是 sealed 接口，
     * 新增一种规则而忘了在这里处理，会直接编译失败 —— 而不是运行期走进某个
     * {@code else} 分支算出一份看起来正常、实际按错误规则得出的划分。
     *
     * @param rule      规则（四种策略之一）
     * @param directory 目录快照（含版本；摘要会带上它）
     * @param basisMs   计算基准时间：开服天数与「目录版本是否可用」都按它判断
     * @return 预览结果（分组 + 排除清单 + 摘要）
     * @throws WarZoneRuleException 校验失败；异常里带<b>全部</b>失败项
     */
    public static PartitionPlan plan(WarZoneRule rule, ZoneDirectorySnapshot directory, long basisMs) {
        if (basisMs < directory.createdAtMs()) {
            throw new WarZoneRuleException(List.of(new WarZoneRuleViolation(ValidationCode.BASIS_TIME_INVALID,
                    "basisMs=" + basisMs + " 早于目录版本生成时间 createdAtMs=" + directory.createdAtMs()
                            + "（目录版本 " + directory.directoryVersion() + "）")));
        }
        return switch (rule) {
            case WarZoneRule.ExplicitList explicit -> planExplicit(explicit, directory, basisMs);
            case WarZoneRule.OpenTimeGrouped grouped -> planOpenTimeGrouped(grouped, directory, basisMs);
            case WarZoneRule.ZoneRangeGrouped ranged -> planZoneRangeGrouped(ranged, directory, basisMs);
            case WarZoneRule.SingletonGlobal singleton -> planSingletonGlobal(singleton, directory, basisMs);
        };
    }

    // ------------------------------------------------------------------ 显式名单

    private static PartitionPlan planExplicit(WarZoneRule.ExplicitList rule, ZoneDirectorySnapshot directory,
            long basisMs) {
        List<WarZoneRuleViolation> violations = new ArrayList<>();
        Map<Integer, Integer> zoneToGroup = new LinkedHashMap<>();
        List<ZoneAssignment> groups = new ArrayList<>(rule.groups().size());

        for (int groupIndex = 0; groupIndex < rule.groups().size(); groupIndex++) {
            List<Integer> members = new ArrayList<>(rule.groups().get(groupIndex));
            if (members.isEmpty()) {
                violations.add(new WarZoneRuleViolation(ValidationCode.EMPTY_GROUP, "第 " + groupIndex + " 组没有成员"));
                continue;
            }
            members.sort(Integer::compare);
            List<Integer> resourceIds = new ArrayList<>();
            String isolationKey = null;
            for (int zoneId : members) {
                if (!directory.contains(zoneId)) {
                    violations.add(new WarZoneRuleViolation(ValidationCode.UNKNOWN_ZONE,
                            "第 " + groupIndex + " 组引用了目录里不存在的 zoneId=" + zoneId
                                    + "（目录版本 " + directory.directoryVersion() + "）"));
                    continue;
                }
                Integer previousGroup = zoneToGroup.put(zoneId, groupIndex);
                if (previousGroup != null) {
                    violations.add(new WarZoneRuleViolation(ValidationCode.DUPLICATE_ASSIGNMENT,
                            "zoneId=" + zoneId + " 同时出现在第 " + previousGroup + " 组与第 " + groupIndex + " 组"));
                }
                ZoneDefinition zone = directory.zone(zoneId);
                int resourceId = zone.resourceId();
                if (!resourceIds.contains(resourceId)) {
                    resourceIds.add(resourceId);
                }
                String key = zone.isolationKey();
                if (key != null) {
                    if (isolationKey == null) {
                        isolationKey = key;
                    } else if (!isolationKey.equals(key)) {
                        violations.add(new WarZoneRuleViolation(ValidationCode.ISOLATION_VIOLATION,
                                "第 " + groupIndex + " 组混了不同隔离域：" + isolationKey + " 与 " + key
                                        + "（zoneId=" + zoneId + "）"));
                    }
                }
            }
            resourceIds.sort(Integer::compare);
            groups.add(new ZoneAssignment(groupIndex, members, resourceIds));
        }

        violations.addAll(mergeUnitSplits(zoneToGroup, directory, rule.allowMergeUnitSplit()));

        // 遗漏：目录里 OPEN 却没被任何组收走的服 —— 这是「管理员漏写一行」的唯一可检出点。
        // 不检出的后果是：发布成功、活动开始，而那个服没有任何战区归属，玩家进去看不到活动，
        // 报错发生在玩家侧而不是发布侧。
        //
        // CLOSED / MAINTENANCE 不在此列：它们的缺席是预期结果，记为排除清单并写明原因。
        // 因此「故意不排某个 OPEN 服」必须通过目录状态表达，不能靠规则少写一行 ——
        // 这条限制记在任务书 §8.3 的第一版范围内（需要按用途排除时再单独设计）。
        List<Exclusion> exclusions = new ArrayList<>();
        for (int zoneId : directory.allZoneIds()) {
            if (zoneToGroup.containsKey(zoneId)) {
                continue;
            }
            ZoneDefinition zone = directory.zone(zoneId);
            if (zone.status() == com.zyd.game.misc.zone.ZoneStatus.OPEN) {
                violations.add(new WarZoneRuleViolation(ValidationCode.MISSING_ZONE,
                        "zoneId=" + zoneId + " 在目录（版本 " + directory.directoryVersion()
                                + "）里是 OPEN，但显式名单没有给它任何组"));
            } else {
                exclusions.add(new Exclusion(zoneId, "状态 " + zone.status() + "，不参与本用途"));
            }
        }
        exclusions.sort((a, b) -> Integer.compare(a.zoneId(), b.zoneId()));

        if (!violations.isEmpty()) {
            throw new WarZoneRuleException(violations);
        }
        groups.sort((a, b) -> Integer.compare(a.groupIndex(), b.groupIndex()));
        String digest = WarZoneDigest.of(rule.purpose(), rule.periodKey(), directory.directoryVersion(),
                rule.ruleVersion(), groups);
        return new PartitionPlan(rule.purpose(), rule.periodKey(), rule.ruleVersion(), directory.directoryVersion(),
                basisMs, groups, exclusions, digest);
    }

    // ------------------------------------------------------------------ 开服时间分组

    private static PartitionPlan planOpenTimeGrouped(WarZoneRule.OpenTimeGrouped rule,
            ZoneDirectorySnapshot directory, long basisMs) {
        List<WarZoneRuleViolation> violations = new ArrayList<>();
        List<Exclusion> exclusions = new ArrayList<>();

        // 以合服单元为原子成员：单元的代表服（最小 zoneId）与最早开服时间决定排序位置。
        Map<Integer, UnitView> units = buildUnits(directory);

        List<UnitView> candidates = new ArrayList<>();
        for (UnitView unit : units.values()) {
            if (!rule.includedStatuses().contains(unit.status)) {
                exclusions.add(new Exclusion(unit.representativeZoneId,
                        "状态 " + unit.status + " 不在规则允许集合 " + rule.includedStatuses() + " 内"));
                continue;
            }
            if (basisMs - unit.earliestOpenTimeMs < rule.minOpenDays() * ONE_DAY_MS) {
                exclusions.add(new Exclusion(unit.representativeZoneId,
                        "按 basisMs 计算开服天数不足 " + rule.minOpenDays() + " 天"));
                continue;
            }
            candidates.add(unit);
        }

        candidates.sort((a, b) -> {
            int byOpenTime = Long.compare(a.earliestOpenTimeMs, b.earliestOpenTimeMs);
            return byOpenTime != 0 ? byOpenTime : Integer.compare(a.representativeZoneId, b.representativeZoneId);
        });

        List<List<UnitView>> chunks = new ArrayList<>();
        for (int i = 0; i < candidates.size(); i += rule.groupSize()) {
            chunks.add(new ArrayList<>(candidates.subList(i, Math.min(i + rule.groupSize(), candidates.size()))));
        }

        if (!chunks.isEmpty()) {
            List<UnitView> last = chunks.get(chunks.size() - 1);
            if (last.size() < rule.groupSize()) {
                if (rule.remainderPolicy() == RemainderPolicy.REJECT) {
                    violations.add(new WarZoneRuleViolation(ValidationCode.GROUP_SIZE_MISMATCH,
                            "末组只有 " + last.size() + " 个合服单元，小于 groupSize=" + rule.groupSize()
                                    + "；处置为 REJECT（若末组偏小可以接受，请显式配置 ACCEPT；"
                                    + "若确实要丢，请显式配置 DROP）"));
                } else if (rule.remainderPolicy() == RemainderPolicy.DROP) {
                    for (UnitView unit : last) {
                        exclusions.add(new Exclusion(unit.representativeZoneId,
                                "末组不足 groupSize=" + rule.groupSize() + "，按 RemainderPolicy.DROP 排除"));
                    }
                    chunks.remove(chunks.size() - 1);
                }
                // ACCEPT：保留末组原样（它可以比其他组小），既不丢服也不阻断发布。
            }
        }

        List<ZoneAssignment> groups = new ArrayList<>(chunks.size());
        for (int groupIndex = 0; groupIndex < chunks.size(); groupIndex++) {
            List<Integer> zoneIds = new ArrayList<>();
            List<Integer> resourceIds = new ArrayList<>();
            String isolationKey = null;
            for (UnitView unit : chunks.get(groupIndex)) {
                zoneIds.addAll(unit.zoneIds);
                resourceIds.add(unit.resourceId);
                if (unit.isolationKey != null) {
                    if (isolationKey == null) {
                        isolationKey = unit.isolationKey;
                    } else if (!isolationKey.equals(unit.isolationKey)) {
                        violations.add(new WarZoneRuleViolation(ValidationCode.ISOLATION_VIOLATION,
                                "第 " + groupIndex + " 组混了不同隔离域：" + isolationKey + " 与 "
                                        + unit.isolationKey + "（zoneId=" + unit.representativeZoneId + "）"));
                    }
                }
            }
            zoneIds.sort(Integer::compare);
            resourceIds.sort(Integer::compare);
            groups.add(new ZoneAssignment(groupIndex, zoneIds, resourceIds));
        }

        exclusions.sort((a, b) -> Integer.compare(a.zoneId(), b.zoneId()));
        if (!violations.isEmpty()) {
            throw new WarZoneRuleException(violations);
        }
        String digest = WarZoneDigest.of(rule.purpose(), rule.periodKey(), directory.directoryVersion(),
                rule.ruleVersion(), groups);
        return new PartitionPlan(rule.purpose(), rule.periodKey(), rule.ruleVersion(), directory.directoryVersion(),
                basisMs, groups, exclusions, digest);
    }

    // ------------------------------------------------------------------ 区服区间分组

    /**
     * 按 zoneId 区间分组：区间下标即组号；空区间不产出组。
     *
     * <p><b>为什么这里也要过「合服单元」这一层</b>：区间的两端口径是运营按编号段说的，
     * 而合服单元是数据上的原子成员。两者冲突时（单元横跨区间边界）默认必须报
     * {@link ValidationCode#MERGE_UNIT_SPLIT} —— 否则同一个单元的两个服会进两个逻辑战区，
     * 两边同时写同一份数据。只有规则显式 {@code allowMergeUnitSplit}（确认该用途不共享写入）时
     * 才按 zone 各自落区间。
     */
    private static PartitionPlan planZoneRangeGrouped(WarZoneRule.ZoneRangeGrouped rule,
            ZoneDirectorySnapshot directory, long basisMs) {
        List<WarZoneRuleViolation> violations = new ArrayList<>();
        List<Exclusion> exclusions = new ArrayList<>();

        List<ZoneIdRange> ranges = rule.ranges();
        for (int i = 0; i < ranges.size(); i++) {
            for (int j = i + 1; j < ranges.size(); j++) {
                int overlapZone = ranges.get(i).firstOverlap(ranges.get(j));
                if (overlapZone >= 0) {
                    violations.add(new WarZoneRuleViolation(ValidationCode.OVERLAPPING_RANGE,
                            "第 " + i + " 个区间 " + ranges.get(i) + " 与第 " + j + " 个区间 " + ranges.get(j)
                                    + " 有交集（例如 zoneId=" + overlapZone + "）"));
                }
            }
        }

        Map<Integer, UnitView> units = buildUnits(directory);
        // 允许拆单元时按 zone 落区间（同一单元的不同服可以进不同战区）；否则按单元整体落区间。
        Map<Integer, List<Integer>> byRangeZones = new TreeMap<>();
        Map<Integer, List<Integer>> byRangeResources = new TreeMap<>();
        Map<Integer, String> rangeIsolation = new TreeMap<>();
        Map<Integer, Integer> rangeIsolationZone = new TreeMap<>();
        for (UnitView unit : units.values()) {
            if (!rule.includedStatuses().contains(unit.status)) {
                exclusions.add(new Exclusion(unit.representativeZoneId,
                        "状态 " + unit.status + " 不在规则允许集合 " + rule.includedStatuses() + " 内"));
                continue;
            }
            if (basisMs - unit.earliestOpenTimeMs < rule.minOpenDays() * ONE_DAY_MS) {
                exclusions.add(new Exclusion(unit.representativeZoneId,
                        "按 basisMs 计算开服天数不足 " + rule.minOpenDays() + " 天"));
                continue;
            }
            if (!rule.allowMergeUnitSplit()) {
                placeWholeUnit(unit, ranges, directory, violations, exclusions, byRangeZones, byRangeResources,
                        rangeIsolation, rangeIsolationZone);
            } else {
                placeSplitUnit(unit, ranges, directory, violations, exclusions, byRangeZones, byRangeResources,
                        rangeIsolation, rangeIsolationZone);
            }
        }

        List<ZoneAssignment> groups = new ArrayList<>();
        int groupIndex = 0;
        for (Map.Entry<Integer, List<Integer>> entry : byRangeZones.entrySet()) {
            List<Integer> zoneIds = entry.getValue();
            if (zoneIds.isEmpty()) {
                continue;
            }
            zoneIds.sort(Integer::compare);
            List<Integer> resourceIds = new ArrayList<>(byRangeResources.getOrDefault(entry.getKey(), List.of()));
            resourceIds.sort(Integer::compare);
            groups.add(new ZoneAssignment(groupIndex++, zoneIds, resourceIds));
        }

        exclusions.sort((a, b) -> Integer.compare(a.zoneId(), b.zoneId()));
        if (!violations.isEmpty()) {
            throw new WarZoneRuleException(violations);
        }
        String digest = WarZoneDigest.of(rule.purpose(), rule.periodKey(), directory.directoryVersion(),
                rule.ruleVersion(), groups);
        return new PartitionPlan(rule.purpose(), rule.periodKey(), rule.ruleVersion(), directory.directoryVersion(),
                basisMs, groups, exclusions, digest);
    }

    // ------------------------------------------------------------------ 区间落位

    /** 整单元落区间：单元必须完整落在一个区间里，横跨边界即报 {@code MERGE_UNIT_SPLIT}。 */
    private static void placeWholeUnit(UnitView unit, List<ZoneIdRange> ranges, ZoneDirectorySnapshot directory,
            List<WarZoneRuleViolation> violations, List<Exclusion> exclusions,
            Map<Integer, List<Integer>> byRangeZones, Map<Integer, List<Integer>> byRangeResources,
            Map<Integer, String> rangeIsolation, Map<Integer, Integer> rangeIsolationZone) {
        int rangeIndex = -1;
        for (int i = 0; i < ranges.size(); i++) {
            ZoneIdRange range = ranges.get(i);
            int inside = 0;
            for (int zoneId : unit.zoneIds) {
                if (range.contains(zoneId)) {
                    inside++;
                }
            }
            if (inside == 0) {
                continue;
            }
            if (inside < unit.zoneIds.size()) {
                violations.add(new WarZoneRuleViolation(ValidationCode.MERGE_UNIT_SPLIT,
                        "合服单元 resourceId=" + unit.resourceId + " 横跨区间 " + range + " 的边界"
                                + "（成员 " + unit.sortedZoneIds() + "）：区间不能把同一合服单元拆到两个战区。"
                                + "若该用途确认不共享写入，请在规则里显式打开 allowMergeUnitSplit"));
                return;
            }
            if (rangeIndex < 0) {
                // 完全落在多个重叠区间时保留第一个 —— 重叠本身已报 OVERLAPPING_RANGE，这次计算一定会失败。
                rangeIndex = i;
            }
        }
        if (rangeIndex < 0) {
            reportNotInAnyRange(unit, directory, violations, exclusions);
            return;
        }
        byRangeZones.computeIfAbsent(rangeIndex, key -> new ArrayList<>()).addAll(unit.zoneIds);
        byRangeResources.computeIfAbsent(rangeIndex, key -> new ArrayList<>()).add(unit.resourceId);
        noteIsolation(unit.isolationKey, unit.representativeZoneId, rangeIndex, ranges, violations,
                rangeIsolation, rangeIsolationZone);
    }

    /** 允许拆单元：每个 zone 各自落区间（同一单元可以进多个战区）。 */
    private static void placeSplitUnit(UnitView unit, List<ZoneIdRange> ranges, ZoneDirectorySnapshot directory,
            List<WarZoneRuleViolation> violations, List<Exclusion> exclusions,
            Map<Integer, List<Integer>> byRangeZones, Map<Integer, List<Integer>> byRangeResources,
            Map<Integer, String> rangeIsolation, Map<Integer, Integer> rangeIsolationZone) {
        boolean any = false;
        for (int zoneId : unit.zoneIds) {
            int rangeIndex = indexOf(ranges, zoneId);
            if (rangeIndex < 0) {
                continue;
            }
            any = true;
            byRangeZones.computeIfAbsent(rangeIndex, key -> new ArrayList<>()).add(zoneId);
            List<Integer> resources = byRangeResources.computeIfAbsent(rangeIndex, key -> new ArrayList<>());
            if (!resources.contains(unit.resourceId)) {
                resources.add(unit.resourceId);
            }
            noteIsolation(unit.isolationKey, zoneId, rangeIndex, ranges, violations,
                    rangeIsolation, rangeIsolationZone);
        }
        if (!any) {
            reportNotInAnyRange(unit, directory, violations, exclusions);
        }
    }

    private static int indexOf(List<ZoneIdRange> ranges, int zoneId) {
        for (int i = 0; i < ranges.size(); i++) {
            if (ranges.get(i).contains(zoneId)) {
                return i;
            }
        }
        return -1;
    }

    private static void reportNotInAnyRange(UnitView unit, ZoneDirectorySnapshot directory,
            List<WarZoneRuleViolation> violations, List<Exclusion> exclusions) {
        if (unit.status == com.zyd.game.misc.zone.ZoneStatus.OPEN) {
            violations.add(new WarZoneRuleViolation(ValidationCode.MISSING_ZONE,
                    "zoneId=" + unit.representativeZoneId + "（resourceId=" + unit.resourceId
                            + "）在目录（版本 " + directory.directoryVersion()
                            + "）里是 OPEN，但不在任何一个区间内"));
        } else {
            exclusions.add(new Exclusion(unit.representativeZoneId, "不在任何区间内，状态 " + unit.status));
        }
    }

    /** 同组混不同隔离域 → {@code ISOLATION_VIOLATION}（每个组只报第一条，避免同一组刷 N 条）。 */
    private static void noteIsolation(String isolationKey, int zoneId, int rangeIndex, List<ZoneIdRange> ranges,
            List<WarZoneRuleViolation> violations, Map<Integer, String> rangeIsolation,
            Map<Integer, Integer> rangeIsolationZone) {
        if (isolationKey == null) {
            return;
        }
        String previous = rangeIsolation.putIfAbsent(rangeIndex, isolationKey);
        if (previous == null) {
            rangeIsolationZone.put(rangeIndex, zoneId);
        } else if (!previous.equals(isolationKey)) {
            violations.add(new WarZoneRuleViolation(ValidationCode.ISOLATION_VIOLATION,
                    "区间 " + ranges.get(rangeIndex) + " 混了不同隔离域：" + previous + " 与 " + isolationKey
                            + "（zoneId=" + rangeIsolationZone.get(rangeIndex) + " 与 " + zoneId + "）"));
        }
    }

    // ------------------------------------------------------------------ 全服唯一域

    /**
     * 全服唯一逻辑战区：所有符合条件的合服单元归入组号 0。
     *
     * <p><b>为什么不复用 {@code OpenTimeGrouped(groupSize = 无限大)}</b>：那种写法要先把
     * {@code groupSize} 设成一个「足够大」的魔数，而它在下一次扩容后会悄悄变成「两组」。
     * 这个规则没有组大小参数，语义上不可能切分。
     */
    private static PartitionPlan planSingletonGlobal(WarZoneRule.SingletonGlobal rule,
            ZoneDirectorySnapshot directory, long basisMs) {
        List<WarZoneRuleViolation> violations = new ArrayList<>();
        List<Exclusion> exclusions = new ArrayList<>();

        Map<Integer, UnitView> units = buildUnits(directory);
        List<UnitView> selected = new ArrayList<>();
        for (UnitView unit : units.values()) {
            if (!rule.includedStatuses().contains(unit.status)) {
                exclusions.add(new Exclusion(unit.representativeZoneId,
                        "状态 " + unit.status + " 不在规则允许集合 " + rule.includedStatuses() + " 内"));
                continue;
            }
            selected.add(unit);
        }

        List<ZoneAssignment> groups = new ArrayList<>();
        if (selected.isEmpty()) {
            if (!rule.allowEmptyDirectory()) {
                violations.add(new WarZoneRuleViolation(ValidationCode.EMPTY_GROUP,
                        "全服唯一域（purpose=" + rule.purpose() + "）没有选中任何合服单元：目录版本 "
                                + directory.directoryVersion() + " 里没有任何单元的状态落在 "
                                + rule.includedStatuses() + " 内（若是预期结果，请显式设置 allowEmptyDirectory=true）"));
            }
        } else {
            String isolationKey = null;
            List<Integer> zoneIds = new ArrayList<>();
            List<Integer> resourceIds = new ArrayList<>();
            for (UnitView unit : selected) {
                zoneIds.addAll(unit.zoneIds);
                resourceIds.add(unit.resourceId);
                if (unit.isolationKey != null) {
                    if (isolationKey == null) {
                        isolationKey = unit.isolationKey;
                    } else if (!isolationKey.equals(unit.isolationKey)) {
                        violations.add(new WarZoneRuleViolation(ValidationCode.ISOLATION_VIOLATION,
                                "全服唯一域混了不同隔离域：" + isolationKey + " 与 " + unit.isolationKey
                                        + "（zoneId=" + unit.representativeZoneId + "）"));
                    }
                }
            }
            zoneIds.sort(Integer::compare);
            resourceIds.sort(Integer::compare);
            groups.add(new ZoneAssignment(0, zoneIds, resourceIds));
        }

        exclusions.sort((a, b) -> Integer.compare(a.zoneId(), b.zoneId()));
        if (!violations.isEmpty()) {
            throw new WarZoneRuleException(violations);
        }
        String digest = WarZoneDigest.of(rule.purpose(), rule.periodKey(), directory.directoryVersion(),
                rule.ruleVersion(), groups);
        return new PartitionPlan(rule.purpose(), rule.periodKey(), rule.ruleVersion(), directory.directoryVersion(),
                basisMs, groups, exclusions, digest);
    }

    /** 以合服单元为原子成员构建计算期视图（按 resourceId 升序，保证确定性遍历）。 */
    private static Map<Integer, UnitView> buildUnits(ZoneDirectorySnapshot directory) {
        Map<Integer, UnitView> units = new TreeMap<>();
        for (ZoneDefinition zone : directory.zones()) {
            UnitView unit = units.computeIfAbsent(zone.resourceId(), id -> new UnitView(id, zone.isolationKey()));
            unit.add(zone);
        }
        return units;
    }

    /** 同一合服单元的成员被分到不同组 → MERGE_UNIT_SPLIT（逐单元报，便于一次改完）。
     *  {@code allowSplit = true} 时跳过（规则显式声明该用途不共享写入）。 */
    private static List<WarZoneRuleViolation> mergeUnitSplits(Map<Integer, Integer> zoneToGroup,
            ZoneDirectorySnapshot directory, boolean allowSplit) {
        if (allowSplit) {
            return List.of();
        }
        List<WarZoneRuleViolation> violations = new ArrayList<>();
        for (Map.Entry<Integer, List<Integer>> entry : directory.resourceGroups().entrySet()) {
            Integer seenGroup = null;
            int seenZone = -1;
            for (int zoneId : entry.getValue()) {
                Integer group = zoneToGroup.get(zoneId);
                if (group == null) {
                    continue;
                }
                if (seenGroup == null) {
                    seenGroup = group;
                    seenZone = zoneId;
                } else if (!seenGroup.equals(group)) {
                    violations.add(new WarZoneRuleViolation(ValidationCode.MERGE_UNIT_SPLIT,
                            "合服单元 resourceId=" + entry.getKey() + " 被拆到不同战区：zoneId=" + seenZone
                                    + " 在第 " + seenGroup + " 组，zoneId=" + zoneId + " 在第 " + group + " 组"));
                    break;
                }
            }
        }
        return violations;
    }

    /** 计算期用的合服单元视图（可变的临时聚合，不外泄）。 */
    private static final class UnitView {

        private final int resourceId;
        private final String isolationKey;
        private final List<Integer> zoneIds = new ArrayList<>();
        private long earliestOpenTimeMs = Long.MAX_VALUE;
        private int representativeZoneId = Integer.MAX_VALUE;
        private com.zyd.game.misc.zone.ZoneStatus status;

        private UnitView(int resourceId, String isolationKey) {
            this.resourceId = resourceId;
            this.isolationKey = isolationKey;
        }

        private void add(ZoneDefinition zone) {
            zoneIds.add(zone.zoneId());
            earliestOpenTimeMs = Math.min(earliestOpenTimeMs, zone.openTimeMs());
            representativeZoneId = Math.min(representativeZoneId, zone.zoneId());
            // 单元的状态取「最宽松」的那个：只要还有一个服是 OPEN，这个单元就还能参与。
            // 理由：合服后 CLOSED 的是旧服 id，数据仍在用；按最严格判会把整个单元错误排除。
            if (status == null || zone.status() == com.zyd.game.misc.zone.ZoneStatus.OPEN) {
                status = zone.status();
            }
        }

        /** 成员副本（升序），只用于报错定位 —— 实体遍历依赖插入顺序，报错需要稳定文本。 */
        private List<Integer> sortedZoneIds() {
            List<Integer> copy = new ArrayList<>(zoneIds);
            copy.sort(Integer::compare);
            return copy;
        }
    }
}
