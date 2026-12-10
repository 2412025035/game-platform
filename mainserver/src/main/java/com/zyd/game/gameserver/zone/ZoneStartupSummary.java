package com.zyd.game.gameserver.zone;

import com.zyd.game.gameserver.zone.config.ZoneConfig;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.TreeSet;

/**
 * 启动期「区服到底加载到了什么」的一句话摘要，以及<b>一个本地区服都没有</b>时的诊断。
 *
 * <p><b>为什么需要它</b>：{@code ZoneManager.init()} 原先在成功路径上<b>一行日志都不打</b> ——
 * 只有 {@code ZoneRuntimeCoordinator} 每建一个区服打一条 {@code create zone}。
 * 于是「加载到 3 个区服」与「一个都没加载到」在日志里的区别只是那几行的有无，
 * 而空表、{@code IsUsing=0}、{@code HostPort4MainServer} 少一位端口<b>三种完全不同的原因</b>
 * 看起来一模一样。后两种的表现是登录回 {@code PARAM_ERROR(101)}、日志里一切正常
 * （这条坑已经写在 {@code mainserver/docs/own-engine-deployment.md} §3.1，但当时只能靠文档提醒，
 * 运行期没有任何信号）。
 *
 * <p>定位：<b>内部实现</b>，只被 {@code ZoneManager#init()} 调用，不对外暴露。
 * 纯函数：不读配置、不打日志、无状态，因此可以脱离引擎与 DB 直接用用例断言。
 *
 * <p><b>并发</b>：无状态，任意线程可调用；实际只在启动期被调用一次。
 */
final class ZoneStartupSummary {

    /** 列表最多列出几个元素：区服多的部署里全量打印会刷屏，而排障只需要认出「是不是同一批」。 */
    private static final int MAX_LISTED = 12;

    private ZoneStartupSummary() {
    }

    /**
     * 拼一条启动摘要。
     *
     * <p>「本机」与「库里」两组计数<b>必须都出现</b>：只有本机计数时，
     * 「库里 0 个」和「库里有 5 个但都不属于本机」看不出区别，而这正是最常见的两种误配。
     *
     * @param nodeId            本进程的节点 id（与 {@code ZoneResource.NodeId} 比较）
     * @param localZoneIds      本机区服 id（已挂上运行期对象的那些），不可为 {@code null}
     * @param localResourceIds  本机合服单元 id，不可为 {@code null}
     * @param globalZoneCount   库里（配置层面）区服总数
     * @param globalResourceCount 库里（配置层面）合服单元总数
     * @param heartbeatPeriodMS 心跳周期，毫秒
     * @param diagnosis         {@link #diagnosis} 的返回值；{@code null} 表示不需要额外解释
     */
    static String summary(int nodeId, Collection<Integer> localZoneIds,
            Collection<Integer> localResourceIds, int globalZoneCount, int globalResourceCount,
            long heartbeatPeriodMS, String diagnosis) {
        StringBuilder sb = new StringBuilder(256);
        sb.append("<ZoneManager> 区服加载完成 nodeId=").append(nodeId);
        sb.append(" 本机区服=").append(localZoneIds.size()).append(" 个");
        appendIds(sb, localZoneIds);
        sb.append(" 本机合服单元=").append(localResourceIds.size()).append(" 个");
        appendIds(sb, localResourceIds);
        sb.append(" 库里区服=").append(globalZoneCount).append(" 个");
        sb.append(" 库里合服单元=").append(globalResourceCount).append(" 个");
        sb.append(" 心跳周期=").append(heartbeatPeriodMS).append("ms");
        if (diagnosis != null) {
            sb.append(" ").append(diagnosis);
        }
        return sb.toString();
    }

    /**
     * 本机一个区服都没加载到时，解释<b>为什么</b>；有本地区服时返回 {@code null}。
     *
     * <p>三种原因分开说，因为处置完全不同：
     * <ul>
     *   <li>库里没有 {@code IsUsing} 的区服行 → 配库问题（{@code IsUsing} 是 {@code tinyint}，只有 1 才算启用）；</li>
     *   <li>有启用行但都还没到运行期 → <b>正常</b>（开服前部署），不该被当成故障；</li>
     *   <li>有运行中的区服但没有一个的 {@code ZoneResource.NodeId} 等于本进程 nodeId → 归属配错，
     *       且这是<b>最贵</b>的一种：服务在跑、端口通、日志干净，只有登录失败。</li>
     * </ul>
     *
     * @param nodeId         本进程的节点 id（0 表示没配 —— 那本身就是一种配错，单独说明）
     * @param allZoneConfigs 库里<b>全部</b>区服配置（不只是本机的），不可为 {@code null}，元素可为 {@code null}
     */
    static String diagnosis(int nodeId, List<ZoneConfig> allZoneConfigs) {
        int usingCount = 0;
        int runtimeCount = 0;
        boolean anyLocal = false;
        TreeSet<Integer> configuredNodeIds = new TreeSet<Integer>();
        for (ZoneConfig zoneConfig : allZoneConfigs) {
            if (zoneConfig == null || !zoneConfig.isUsing()) {
                continue;
            }
            usingCount++;
            if (!zoneConfig.isAtRunTime()) {
                continue;
            }
            runtimeCount++;
            int zoneNodeId = zoneConfig.getResourceConfig() == null
                    ? 0 : zoneConfig.getResourceConfig().getNodeId();
            configuredNodeIds.add(Integer.valueOf(zoneNodeId));
            if (nodeId > 0 && zoneNodeId == nodeId) {
                anyLocal = true;
            }
        }
        if (anyLocal) {
            return null;
        }
        if (usingCount == 0) {
            return "诊断：库里 ZoneConfig 没有 IsUsing 的区服行（该列是 tinyint，只有 1 才算启用）。"
                    + "本进程因此不会承载任何区服，登录会回 PARAM_ERROR(101)。";
        }
        if (runtimeCount == 0) {
            return "诊断：库里 " + usingCount + " 个启用区服都还没到运行期（开服时间未到或 IsAtRunTime 为 0），"
                    + "开服前部署时本机没有区服是正常状态。";
        }
        if (nodeId <= 0) {
            return "诊断：本进程没有配置 nodeId（-D" + NodeIdConfig.PROPERTY + "），"
                    + "库里现有运行中区服的 ZoneResource.NodeId=" + limited(configuredNodeIds)
                    + "。归属判断按 nodeId 做，没有 nodeId 就一个区服都不会属于本机。";
        }
        return "诊断：库里 " + runtimeCount + " 个运行中的区服，没有一个的 ZoneResource.NodeId 等于本进程 nodeId="
                + nodeId + "；库里现有取值=" + limited(configuredNodeIds)
                + "（0 表示该单元的 NodeId 还没回填，永远不属于任何节点）。"
                + "表现是服务在跑、端口通、日志干净，但登录回 PARAM_ERROR(101)。"
                + "处置：把 ZoneResource.NodeId 改成 " + nodeId + "（或改启动参数的 nodeId 与库一致）。";
    }

    private static void appendIds(StringBuilder sb, Collection<Integer> ids) {
        if (ids.isEmpty()) {
            return;
        }
        sb.append(" ").append(limited(new TreeSet<Integer>(ids)));
    }

    /** 超过 {@value #MAX_LISTED} 个只列前几个：目的是让人认出「是不是同一批」，不是导出全表。 */
    private static String limited(Collection<?> values) {
        List<Object> list = new ArrayList<Object>(values);
        if (list.size() <= MAX_LISTED) {
            return list.toString();
        }
        return list.subList(0, MAX_LISTED) + "…（共 " + list.size() + " 个）";
    }
}
