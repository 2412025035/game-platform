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
 * <h2>统一流水线（两种策略共用，顺序不能变）</h2>
 * <pre>
 * 按合服映射归一（以 resourceId 为单位） → 筛选（状态 / 最低开服天数）
 *   → 分组（显式名单 或 开服时间排序 + 组大小）
 *   → 校验（未知/重复/遗漏/拆单元/隔离/组大小/空组/基准时间）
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
     * @param rule      规则（两种策略之一）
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
        return rule instanceof WarZoneRule.ExplicitList explicit
                ? planExplicit(explicit, directory, basisMs)
                : planOpenTimeGrouped((WarZoneRule.OpenTimeGrouped) rule, directory, basisMs);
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

        violations.addAll(mergeUnitSplits(zoneToGroup, directory));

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
        Map<Integer, UnitView> units = new TreeMap<>();
        for (ZoneDefinition zone : directory.zones()) {
            UnitView unit = units.computeIfAbsent(zone.resourceId(), id -> new UnitView(id, zone.isolationKey()));
            unit.add(zone);
        }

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
                                    + "；处置为 REJECT（若确实要丢，请显式配置 DROP）"));
                } else {
                    for (UnitView unit : last) {
                        exclusions.add(new Exclusion(unit.representativeZoneId,
                                "末组不足 groupSize=" + rule.groupSize() + "，按 RemainderPolicy.DROP 排除"));
                    }
                    chunks.remove(chunks.size() - 1);
                }
            }
        }

        List<ZoneAssignment> groups = new ArrayList<>(chunks.size());
        for (int groupIndex = 0; groupIndex < chunks.size(); groupIndex++) {
            List<Integer> zoneIds = new ArrayList<>();
            List<Integer> resourceIds = new ArrayList<>();
            for (UnitView unit : chunks.get(groupIndex)) {
                zoneIds.addAll(unit.zoneIds);
                resourceIds.add(unit.resourceId);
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

    /** 同一合服单元的成员被分到不同组 → MERGE_UNIT_SPLIT（逐单元报，便于一次改完）。 */
    private static List<WarZoneRuleViolation> mergeUnitSplits(Map<Integer, Integer> zoneToGroup,
            ZoneDirectorySnapshot directory) {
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
    }
}
