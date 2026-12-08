package com.zyd.game.misc.warzone.placement;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.TreeSet;

import com.zyd.game.misc.warzone.WarZone;
import com.zyd.game.misc.warzone.WarZoneSnapshot;

/**
 * 承载分片的<b>纯计算</b>：战区快照 + 策略 + 节点目录 → 预览（{@link PlacementPlan}）。
 *
 * <h2>统一流水线（顺序不能变）</h2>
 * <pre>
 * 校验用途与上期版本 → 索引节点（去重） → 解析显式指定（整组不可拆）
 *   → 未固定的组自动铺排（CONTIGUOUS_PACK / WEIGHTED_BALANCE）
 *   → 计算每组代次（ownerEpoch） → 摘要与差异
 * </pre>
 *
 * <p><b>为什么显式指定先算</b>：{@link AutoPlacementStrategy} 的两种模式都只看「还没被指定的组」。
 * 先把指定落下来，自动铺排才能把它们已占的容量算进去；反过来的话，
 * 自动分片会把一整台机器填满，然后指定的那一组再挤进去导致超载。
 *
 * <p><b>为什么结果必须确定性</b>：同一份输入（节点列表即使换顺序）必须算出同一份方案与摘要。
 * 否则两个进程会各自发布一份「都符合策略」的方案，而差异只有在玩家跨服时才会暴露。
 * 具体做法：节点按 {@code nodeId} 升序、组按 {@code groupIndex} 升序、并列时一律用 {@code nodeId} 兜底。
 *
 * <p><b>代次（{@code ownerEpoch}）怎么算</b>：以同一 {@code (purpose, snapshotVersion)} 的
 * 上一份承载方案为基准 —— 同一节点沿用原代次；换了节点则 {@code 上一代次 + 1}；
 * 首次承载为 1。持久化侧可以在此基础上再抬高（例如租约重取），但<b>不得回退</b>。
 *
 * <p><b>并发</b>：无状态（只有静态方法），可被任意线程同时调用。
 */
public final class ShardPlacementCalculator {

    private ShardPlacementCalculator() {
    }

    /**
     * 计算一次承载方案（不发布、无副作用）。
     *
     * @param snapshot          内层分片结果（决定有哪些逻辑战区、每组哪些服）
     * @param policy            承载策略
     * @param nodes             节点目录快照（顺序无关）
     * @param previousPlacement 同一战区版本的上一份承载方案；首次发布传 {@link Optional#empty()}
     * @return 承载预览（归属 + 差异 + 摘要）
     * @throws PlacementException 校验失败；异常里带<b>全部</b>失败项
     */
    public static PlacementPlan plan(WarZoneSnapshot snapshot, PlacementPolicy policy,
                                     List<CrossNodeInfo> nodes, Optional<PlacementSnapshot> previousPlacement) {
        Objects.requireNonNull(snapshot, "snapshot");
        Objects.requireNonNull(policy, "policy");
        Objects.requireNonNull(nodes, "nodes");
        Objects.requireNonNull(previousPlacement, "previousPlacement");

        if (!snapshot.purpose().equals(policy.purpose())) {
            throw new PlacementException(List.of(new PlacementViolation(PlacementCode.PURPOSE_MISMATCH,
                    "策略 purpose=" + policy.purpose() + " 与战区快照 purpose=" + snapshot.purpose()
                            + " 不一致：拿 A 活动的策略去排 B 活动的快照，得到的承载方案没有意义")));
        }
        if (previousPlacement.isPresent()) {
            PlacementSnapshot previous = previousPlacement.get();
            if (previous.snapshotVersion() != snapshot.snapshotVersion()) {
                throw new PlacementException(List.of(new PlacementViolation(
                        PlacementCode.PREVIOUS_VERSION_MISMATCH,
                        "上一份承载方案 snapshotVersion=" + previous.snapshotVersion()
                                + " 与本次 snapshotVersion=" + snapshot.snapshotVersion()
                                + " 不一致：跨期沿用会把上一期的主节点与代次带进新一期")));
            }
            if (!previous.purpose().equals(snapshot.purpose())) {
                throw new PlacementException(List.of(new PlacementViolation(PlacementCode.PURPOSE_MISMATCH,
                        "上一份承载方案 purpose=" + previous.purpose() + " 与本次 purpose="
                                + snapshot.purpose() + " 不一致")));
            }
        }

        List<PlacementViolation> violations = new ArrayList<>();
        Map<String, CrossNodeInfo> byId = indexNodes(nodes, violations);
        if (!violations.isEmpty()) {
            throw new PlacementException(violations);
        }

        List<WarZone> warZones = snapshot.warZones();
        Map<Integer, WarZone> byGroup = new TreeMap<>();
        for (WarZone warZone : warZones) {
            byGroup.put(warZone.ref().groupIndex(), warZone);
        }

        Map<Integer, String> owners = resolvePins(warZones, policy, byId, violations);
        if (!violations.isEmpty()) {
            throw new PlacementException(violations);
        }

        Map<String, Integer> zoneLoad = new LinkedHashMap<>();
        Map<String, Integer> groupLoad = new LinkedHashMap<>();
        for (Map.Entry<Integer, String> entry : owners.entrySet()) {
            addLoad(entry.getValue(), byGroup.get(entry.getKey()).zoneIds().size(), zoneLoad, groupLoad);
        }

        List<WarZone> unpinned = new ArrayList<>();
        for (WarZone warZone : warZones) {
            if (!owners.containsKey(warZone.ref().groupIndex())) {
                unpinned.add(warZone);
            }
        }

        if (!unpinned.isEmpty()) {
            List<CrossNodeInfo> candidates = eligiblePrimaries(policy, byId);
            if (candidates.isEmpty()) {
                violations.add(new PlacementViolation(PlacementCode.NO_ELIGIBLE_NODE,
                        "池 " + policy.nodePool() + " 里没有可用的 PRIMARY 节点（要求 status=UP 且启用 purpose="
                                + policy.purpose() + "），但有 " + unpinned.size() + " 个组需要自动分配"));
            } else {
                switch (policy.autoStrategy()) {
                    case CONTIGUOUS_PACK -> packContiguous(unpinned, policy, candidates, owners, zoneLoad, groupLoad,
                            violations);
                    case WEIGHTED_BALANCE -> balanceWeighted(unpinned, policy, candidates, previousPlacement, owners,
                            zoneLoad, groupLoad, violations);
                }
            }
        }
        if (!violations.isEmpty()) {
            throw new PlacementException(violations);
        }

        List<GroupPlacement> placements = new ArrayList<>(warZones.size());
        for (WarZone warZone : warZones) {
            int groupIndex = warZone.ref().groupIndex();
            String owner = owners.get(groupIndex);
            placements.add(new GroupPlacement(groupIndex, owner, nextEpoch(groupIndex, owner, previousPlacement)));
        }
        String digest = PlacementDigest.of(policy.purpose(), snapshot.snapshotVersion(),
                policy.policyVersion(), placements);
        PlacementDiff diff = PlacementDiff.between(previousPlacement.orElse(null), policy.purpose(),
                snapshot.snapshotVersion(), placements);
        return new PlacementPlan(policy.purpose(), snapshot.snapshotVersion(), policy.policyVersion(), placements,
                diff, digest);
    }

    // ------------------------------------------------------------------ 节点索引

    private static Map<String, CrossNodeInfo> indexNodes(List<CrossNodeInfo> nodes,
                                                        List<PlacementViolation> violations) {
        Map<String, CrossNodeInfo> byId = new TreeMap<>();
        for (CrossNodeInfo node : nodes) {
            Objects.requireNonNull(node, "nodes 元素");
            CrossNodeInfo previous = byId.put(node.nodeId(), node);
            if (previous != null) {
                violations.add(new PlacementViolation(PlacementCode.DUPLICATE_NODE,
                        "节点目录里 nodeId=" + node.nodeId() + " 出现了两次（" + previous.host() + ":"
                                + previous.port() + " 与 " + node.host() + ":" + node.port()
                                + "）：同一 id 两份地址时无法判断该用哪一份"));
            }
        }
        return byId;
    }

    // ------------------------------------------------------------------ 显式指定

    private static Map<Integer, String> resolvePins(List<WarZone> warZones, PlacementPolicy policy,
                                                    Map<String, CrossNodeInfo> byId,
                                                    List<PlacementViolation> violations) {
        Map<Integer, List<PinOverride>> claims = new TreeMap<>();
        for (PinOverride pin : policy.pinOverrides()) {
            switch (pin) {
                case PinOverride.AllGroups all -> {
                    for (WarZone warZone : warZones) {
                        claims.computeIfAbsent(warZone.ref().groupIndex(), key -> new ArrayList<>()).add(all);
                    }
                }
                case PinOverride.SpecificGroup specific -> {
                    boolean exists = false;
                    for (WarZone warZone : warZones) {
                        if (warZone.ref().groupIndex() == specific.groupIndex()) {
                            exists = true;
                            break;
                        }
                    }
                    if (!exists) {
                        violations.add(new PlacementViolation(PlacementCode.UNKNOWN_GROUP,
                                "显式指定引用了快照里不存在的组号 groupIndex=" + specific.groupIndex()
                                        + "（本次快照共 " + warZones.size() + " 个组）"));
                        continue;
                    }
                    claims.computeIfAbsent(specific.groupIndex(), key -> new ArrayList<>()).add(specific);
                }
                case PinOverride.ZoneRange range -> {
                    for (WarZone warZone : warZones) {
                        int groupIndex = warZone.ref().groupIndex();
                        int inside = 0;
                        List<Integer> outsideZones = new ArrayList<>();
                        for (int zoneId : warZone.zoneIds()) {
                            if (range.contains(zoneId)) {
                                inside++;
                            } else {
                                outsideZones.add(zoneId);
                            }
                        }
                        if (inside == 0) {
                            continue;
                        }
                        if (!outsideZones.isEmpty()) {
                            violations.add(new PlacementViolation(PlacementCode.GROUP_PLACEMENT_SPLIT,
                                    "区间 " + range + " 只覆盖了第 " + groupIndex + " 组的一部分：落在区间外的 zoneId="
                                            + outsideZones + "（一个逻辑战区只能由一台节点承载，不能用区间把它切两半）"));
                            continue;
                        }
                        claims.computeIfAbsent(groupIndex, key -> new ArrayList<>()).add(range);
                    }
                }
            }
        }

        Map<Integer, String> pinned = new TreeMap<>();
        for (Map.Entry<Integer, List<PinOverride>> entry : claims.entrySet()) {
            int groupIndex = entry.getKey();
            TreeSet<String> targets = new TreeSet<>();
            for (PinOverride pin : entry.getValue()) {
                targets.add(pin.targetNodeId());
            }
            if (targets.size() > 1) {
                violations.add(new PlacementViolation(PlacementCode.CONFLICTING_PIN,
                        "第 " + groupIndex + " 组被多条显式指定指向不同节点：" + targets
                                + "（不做「后者覆盖前者」的猜测）"));
                continue;
            }
            String target = targets.first();
            CrossNodeInfo node = byId.get(target);
            if (node == null) {
                violations.add(new PlacementViolation(PlacementCode.UNKNOWN_NODE,
                        "第 " + groupIndex + " 组指定的节点 nodeId=" + target + " 没有注册（已注册："
                                + byId.keySet() + "）"));
                continue;
            }
            if (!requireUsable(node, policy.purpose(), "第 " + groupIndex + " 组的显式指定", violations)) {
                continue;
            }
            pinned.put(groupIndex, target);
        }
        return pinned;
    }

    private static boolean requireUsable(CrossNodeInfo node, String purpose, String where,
                                         List<PlacementViolation> violations) {
        if (node.status() != CrossNodeStatus.UP) {
            violations.add(new PlacementViolation(PlacementCode.PIN_TARGET_UNAVAILABLE,
                    where + " 指向 nodeId=" + node.nodeId() + "，但它当前状态是 " + node.status()
                            + "（只有 UP 的节点可以承接承载）"));
            return false;
        }
        if (!node.supports(purpose)) {
            violations.add(new PlacementViolation(PlacementCode.CAPABILITY_MISMATCH,
                    where + " 指向 nodeId=" + node.nodeId() + "，但它没有启用 purpose=" + purpose
                            + "（已启用：" + node.enabledPurposes() + "）"));
            return false;
        }
        return true;
    }

    private static List<CrossNodeInfo> eligiblePrimaries(PlacementPolicy policy, Map<String, CrossNodeInfo> byId) {
        List<CrossNodeInfo> candidates = new ArrayList<>();
        for (CrossNodeInfo node : byId.values()) {
            if (node.role() != CrossNodeRole.PRIMARY) {
                continue;
            }
            if (node.status() != CrossNodeStatus.UP) {
                continue;
            }
            if (!node.inPool(policy.nodePool())) {
                continue;
            }
            if (!node.supports(policy.purpose())) {
                continue;
            }
            candidates.add(node);
        }
        return candidates;
    }

    // ------------------------------------------------------------------ 自动铺排

    private static void packContiguous(List<WarZone> unpinned, PlacementPolicy policy,
                                       List<CrossNodeInfo> candidates, Map<Integer, String> owners,
                                       Map<String, Integer> zoneLoad, Map<String, Integer> groupLoad,
                                       List<PlacementViolation> violations) {
        int cursor = 0;
        for (WarZone warZone : unpinned) {
            int groupIndex = warZone.ref().groupIndex();
            int zones = warZone.zoneIds().size();
            boolean placed = false;
            while (cursor < candidates.size()) {
                CrossNodeInfo node = candidates.get(cursor);
                if (fits(node.nodeId(), zones, policy, zoneLoad, groupLoad)) {
                    owners.put(groupIndex, node.nodeId());
                    addLoad(node.nodeId(), zones, zoneLoad, groupLoad);
                    placed = true;
                    break;
                }
                // 连续打包的语义是「装满就顺延」，不回头找前面节点的剩余容量。
                cursor++;
            }
            if (!placed) {
                violations.add(new PlacementViolation(PlacementCode.INSUFFICIENT_CAPACITY,
                        "第 " + groupIndex + " 组（" + zones + " 个服）无法装入候选节点：池 " + policy.nodePool()
                                + " 内 " + candidates.size() + " 台节点已达上限（maxZonesPerNode="
                                + policy.maxZonesPerNode() + "，maxGroupsPerNode=" + policy.maxGroupsPerNode()
                                + "）；请扩容节点或提高上限"));
                return;
            }
        }
    }

    private static void balanceWeighted(List<WarZone> unpinned, PlacementPolicy policy,
                                        List<CrossNodeInfo> candidates,
                                        Optional<PlacementSnapshot> previousPlacement,
                                        Map<Integer, String> owners, Map<String, Integer> zoneLoad,
                                        Map<String, Integer> groupLoad, List<PlacementViolation> violations) {
        for (WarZone warZone : unpinned) {
            int groupIndex = warZone.ref().groupIndex();
            int zones = warZone.zoneIds().size();
            CrossNodeInfo chosen = null;

            if (policy.stickyToPreviousPeriod() && previousPlacement.isPresent()) {
                String previousOwner = previousPlacement.get().placementOf(groupIndex)
                        .map(GroupPlacement::ownerNodeId).orElse(null);
                if (previousOwner != null) {
                    for (CrossNodeInfo node : candidates) {
                        if (node.nodeId().equals(previousOwner)
                                && fits(node.nodeId(), zones, policy, zoneLoad, groupLoad)) {
                            chosen = node;
                            break;
                        }
                    }
                }
            }
            if (chosen == null) {
                for (CrossNodeInfo node : candidates) {
                    if (!fits(node.nodeId(), zones, policy, zoneLoad, groupLoad)) {
                        continue;
                    }
                    if (chosen == null || lighter(node, chosen, zoneLoad)) {
                        chosen = node;
                    }
                }
            }
            if (chosen == null) {
                violations.add(new PlacementViolation(PlacementCode.INSUFFICIENT_CAPACITY,
                        "第 " + groupIndex + " 组（" + zones + " 个服）在池 " + policy.nodePool()
                                + " 内找不到未超上限的节点（maxZonesPerNode=" + policy.maxZonesPerNode()
                                + "，maxGroupsPerNode=" + policy.maxGroupsPerNode() + "）；请扩容或提高上限"));
                return;
            }
            owners.put(groupIndex, chosen.nodeId());
            addLoad(chosen.nodeId(), zones, zoneLoad, groupLoad);
        }
    }

    private static boolean fits(String nodeId, int zones, PlacementPolicy policy,
                                Map<String, Integer> zoneLoad, Map<String, Integer> groupLoad) {
        if (policy.maxZonesPerNode() > 0 && loadOf(nodeId, zoneLoad) + zones > policy.maxZonesPerNode()) {
            return false;
        }
        return policy.maxGroupsPerNode() <= 0 || loadOf(nodeId, groupLoad) + 1 <= policy.maxGroupsPerNode();
    }

    /** 用交叉相乘比较「已载区服数 / 权重」，避免浮点；比值相同按 nodeId 兜底保证确定性。 */
    private static boolean lighter(CrossNodeInfo candidate, CrossNodeInfo current,
                                   Map<String, Integer> zoneLoad) {
        long candidateScaled = (long) loadOf(candidate.nodeId(), zoneLoad) * current.weight();
        long currentScaled = (long) loadOf(current.nodeId(), zoneLoad) * candidate.weight();
        if (candidateScaled != currentScaled) {
            return candidateScaled < currentScaled;
        }
        return candidate.nodeId().compareTo(current.nodeId()) < 0;
    }

    private static int loadOf(String nodeId, Map<String, Integer> load) {
        Integer value = load.get(nodeId);
        return value == null ? 0 : value;
    }

    private static void addLoad(String nodeId, int zones, Map<String, Integer> zoneLoad,
                                Map<String, Integer> groupLoad) {
        zoneLoad.merge(nodeId, zones, Integer::sum);
        groupLoad.merge(nodeId, 1, Integer::sum);
    }

    // ------------------------------------------------------------------ 代次

    private static long nextEpoch(int groupIndex, String ownerNodeId,
                                  Optional<PlacementSnapshot> previousPlacement) {
        if (previousPlacement.isEmpty()) {
            return 1L;
        }
        GroupPlacement previous = previousPlacement.get().placementOf(groupIndex).orElse(null);
        if (previous == null) {
            return 1L;
        }
        if (previous.ownerNodeId().equals(ownerNodeId)) {
            return previous.ownerEpoch();
        }
        return previous.ownerEpoch() + 1;
    }
}
