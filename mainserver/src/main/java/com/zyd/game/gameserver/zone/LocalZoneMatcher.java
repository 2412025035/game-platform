package com.zyd.game.gameserver.zone;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;

import com.zyd.game.base.util.Strings;
import com.zyd.game.gameserver.zone.config.ZoneConfig;
import com.zyd.game.gameserver.zone.placement.PlacementRuntime;
import com.zyd.game.gameserver.zone.placement.UnitPlacement;

/**
 * <b>「哪些区服属于本机」的判定</b>（无状态纯函数）。
 *
 * <p><b>判据是 {@code ZoneResource.NodeId}</b>：区服通过 {@code getResourceConfig().getNodeId()}
 * 拿到它所属单元的节点 id，与本进程的 {@code nodeId} 比较。这条口径有三个好处，都是旧口径
 * 「逐字比较 {@code Host:Port}」的失败模式：
 * <ul>
 *   <li><b>换机器不用改运营数据</b>：旧口径下改一位端口 → 一个区服都不属于本机 →
 *       登录回 {@code PARAM_ERROR(101)}，而日志完全看不出是端口问题（实测踩过）；</li>
 *   <li><b>同单元拆进程在 schema 层就不可能</b>：节点 id 挂在合服单元上，一个单元只有一行，
 *       不存在「同单元两行配到不同进程」；</li>
 *   <li><b>地址与归属解耦</b>：{@code Host:Port} 属于部署数据，{@code NodeId} 属于归属数据。</li>
 * </ul>
 *
 * <p><b>为什么是接口而不是只有一个静态方法</b>：用例需要"不按本机配置过滤"的口径
 * （{@link #acceptAll()}）—— 否则用例得去伪造配置才能让区服"属于本机"。
 *
 * <p><b>并发</b>：实现无状态，可跨线程共享。
 */
public interface LocalZoneMatcher {

    /** 该区服是否由本进程承载。 */
    boolean isLocal(ZoneConfig zoneConfig);

    /**
     * 生产口径：<b>先看运行期归属快照，没有结论再看 {@code ZoneResource.NodeId}</b>。
     *
     * <p><b>为什么归属快照优先</b>：{@code ZoneResource.NodeId} 是<b>意图</b>；切主过程中
     * 运行期租约（{@code game_unit_lease}）才是「此刻谁持有」。只看静态字段会让旧主在
     * {@code DRAINING}/{@code FENCED} 期间继续加载/保留区服，或者让新主永远等不到单元。
     *
     * <p><b>状态怎么映射</b>：
     * <ul>
     *   <li>{@code ALLOW}（ACTIVE 且本机持有）→ 本机；</li>
     *   <li>{@code MIGRATING}（DRAINING/FLUSHED）→ <b>仍算本机</b>：要留着它排空与刷库，
     *       新登录/新写由归属闸拒绝；</li>
     *   <li>{@code NOT_OWNER}（FENCED/归属在别的节点）→ 不是本机（卸载）；</li>
     *   <li>{@code UNKNOWN}（没有租约行 / 控制面还没结论）→ 回落到静态 {@code NodeId}。</li>
     * </ul>
     *
     * <p><b>{@code nodeId <= 0} 直接抛</b>：那是「没配」或「配错」，返回「谁都不属于」会让
     * 本机静默承载零个区服（现象：登录回 101）。
     *
     * <p><b>{@code NodeId=0} 的单元永远不属于任何节点</b>（fail-closed）：宁可「一个区服都没起来」
     * 并在启动摘要里打诊断，也不猜一个节点。
     */
    static LocalZoneMatcher byNodeId(int nodeId) {
        if (nodeId <= 0) {
            throw new IllegalArgumentException("<LocalZoneMatcher> nodeId 必须为正：" + nodeId);
        }
        return zoneConfig -> {
            if (zoneConfig == null
                    || !zoneConfig.isUsing()
                    || !zoneConfig.isAtRunTime()
                    || zoneConfig.getResourceConfig() == null) {
                return false;
            }
            PlacementRuntime runtime = PlacementRuntime.current().orElse(null);
            if (runtime != null) {
                UnitPlacement placement = runtime.snapshot()
                        .placementOf(zoneConfig.getZoneResourceId()).orElse(null);
                if (placement != null) {
                    switch (placement.state()) {
                        case ACTIVE:
                        case DRAINING:
                        case FLUSHED:
                            // 归属快照说谁持有就谁持有；DRAINING/FLUSHED 仍留在本机排空。
                            return placement.ownerNodeId() == nodeId;
                        case FENCED:
                            return false;
                        case UNKNOWN:
                        default:
                            // 没有结论 → 按静态 NodeId（接入前行为）。
                            break;
                    }
                }
            }
            return zoneConfig.getResourceConfig().getNodeId() == nodeId;
        };
    }

    /** 用例口径：不过滤（全部视为本机）。 */
    static LocalZoneMatcher acceptAll() {
        return zoneConfig -> true;
    }

    /**
     * 只保留本机承载的区服（保持入参顺序）。
     *
     * @return 新列表；入参为 {@code null} 时返回空列表
     */
    default List<ZoneConfig> filter(List<ZoneConfig> zoneConfigList) {
        List<ZoneConfig> result = new ArrayList<ZoneConfig>();
        if (zoneConfigList == null) {
            return result;
        }
        for (ZoneConfig zoneConfig : zoneConfigList) {
            if (isLocal(zoneConfig)) {
                result.add(zoneConfig);
            }
        }
        return result;
    }

    /**
     * 检出「同一个合服单元被拆到多个进程」并打一条 WARN。
     *
     * <p><b>2026-12-02 起这条检查已删除</b>：归属字段从 {@code ZoneConfig.HostPort4MainServer}
     * 上移到 {@code ZoneResource.NodeId} 之后，「同单元拆进程」在 schema 层就不可能发生
     * （一个单元只有一行，一行只有一个 nodeId）。留着这条检查只会读一个已经不存在的字段。
     *
     * <p>仍然保留的风险点：{@code ZoneResource.NodeId = 0}（还没回填）的单元永远不属于任何节点 ——
     * 那不是「拆进程」，而是「没归属」，由启动摘要的诊断说明（{@code ZoneStartupSummary}）。
     */
    static void warnIfUnitSplitAcrossProcesses(Logger logger, List<ZoneConfig> zoneConfigList) {
        if (zoneConfigList == null || zoneConfigList.isEmpty()) {
            return;
        }
        Map<Integer, Map<Integer, Set<Integer>>> unitToNodes = new HashMap<Integer, Map<Integer, Set<Integer>>>();
        for (ZoneConfig zoneConfig : zoneConfigList) {
            if (!zoneConfig.isUsing()) {
                continue;
            }
            Map<Integer, Set<Integer>> nodeToZoneIds = unitToNodes.get(zoneConfig.getZoneResourceId());
            if (nodeToZoneIds == null) {
                nodeToZoneIds = new HashMap<Integer, Set<Integer>>();
                unitToNodes.put(zoneConfig.getZoneResourceId(), nodeToZoneIds);
            }
            int nodeId = zoneConfig.getResourceConfig() == null ? 0 : zoneConfig.getResourceConfig().getNodeId();
            Set<Integer> zoneIds = nodeToZoneIds.get(Integer.valueOf(nodeId));
            if (zoneIds == null) {
                zoneIds = new HashSet<Integer>();
                nodeToZoneIds.put(Integer.valueOf(nodeId), zoneIds);
            }
            zoneIds.add(zoneConfig.getZoneId());
        }
        for (Map.Entry<Integer, Map<Integer, Set<Integer>>> entry : unitToNodes.entrySet()) {
            Map<Integer, Set<Integer>> nodeToZoneIds = entry.getValue();
            if (nodeToZoneIds.size() <= 1) {
                continue;
            }
            StringBuilder sb = new StringBuilder(256);
            sb.append('{');
            sb.append("\"zoneResourceId\":").append(entry.getKey()).append(',');
            sb.append("\"nodeNum\":").append(nodeToZoneIds.size()).append(',');
            sb.append("\"nodes\":[");
            boolean first = true;
            for (Map.Entry<Integer, Set<Integer>> nodeEntry : nodeToZoneIds.entrySet()) {
                if (!first) {
                    sb.append(',');
                }
                first = false;
                List<Integer> zoneIdList = new ArrayList<Integer>(nodeEntry.getValue());
                Collections.sort(zoneIdList);
                sb.append('{');
                sb.append("\"nodeId\":").append(nodeEntry.getKey()).append(',');
                sb.append("\"zoneIds\":[").append(Strings.join(zoneIdList, ",")).append(']');
                sb.append('}');
            }
            sb.append("]}");
            logger.warn("<LocalZoneMatcher> 同一个合服单元 id 出现在多个节点上！info={}", sb);
        }
    }
}
