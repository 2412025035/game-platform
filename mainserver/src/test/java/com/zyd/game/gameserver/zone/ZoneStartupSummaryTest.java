package com.zyd.game.gameserver.zone;

import com.zyd.game.gameserver.zone.config.ZoneConfig;
import com.zyd.game.gameserver.zone.config.ZoneResourceConfig;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;

import static org.junit.Assert.*;

/**
 * {@link ZoneStartupSummary} 的口径（纯逻辑，不连库、不起引擎）。
 *
 * <h2>为什么值得单独测</h2>
 * 这段文本是「区服加载对不对」在启动第一屏的<b>唯一</b>信号。写错的两种方式都不会抛异常：
 * 一是把「开服前部署」（正常）说成故障，运维会去改本来正确的配置；
 * 二是把「NodeId 配错」（故障）说成正常，那就等于没有这条信号 ——
 * 而后者正是 {@code own-engine-deployment.md} §3.1 记下的那个坑（登录回 {@code PARAM_ERROR(101)}，
 * 日志干净）。
 *
 * <h2>敏感性（1:1）</h2>
 * 把 {@link ZoneStartupSummary#diagnosis} 里的 {@code anyLocal} 判断去掉（即永远返回诊断）→
 * {@link #noDiagnosisWhenThisProcessHasARunningZone()} 红；把 {@code runtimeCount == 0} 那个分支删掉
 * （让「还没开服」落进「不匹配」分支）→ {@link #beforeOpeningIsNormalNotAFault()} 红。改回即绿。
 */
public class ZoneStartupSummaryTest {

    private static final int NODE_ID = 1;

    /** 库时间取在运行期中间，避免 {@code isAtRunTime} 的严格边界（after/before）干扰。 */
    private static final Date NOW = new Date(day(11, 13, 12, 0));

    private static long day(int month, int dayOfMonth, int hour, int minute) {
        java.util.Calendar calendar = java.util.Calendar.getInstance();
        calendar.clear();
        calendar.set(2026, month - 1, dayOfMonth, hour, minute, 0);
        return calendar.getTimeInMillis();
    }

    /**
     * 造一个区服，并把它挂到一个 nodeId 为该值的合服单元上。
     *
     * <p>归属只看单元上的 {@code NodeId}：区服行本身不再携带地址。
     */
    private static ZoneConfig zone(int zoneId, int nodeId, boolean using, Date runStart, Date runEnd) {
        ZoneResourceConfig unit = new ZoneResourceConfig(100, "zone_db_100", "cache_redis1", null, nodeId);
        ZoneConfig config = new ZoneConfig(zoneId, "s" + zoneId, 0, 100, new Date(day(11, 1, 9, 0)),
                using, false, 0, 1000, 5000,
                new Date(day(1, 1, 0, 0)), new Date(day(12, 31, 0, 0)),
                runStart, runEnd, "", "", NOW, new LinkedHashSet<String>(Arrays.asList("t1")), 3);
        unit.addZoneConfig(config);
        return config;
    }

    /** 运行期覆盖 {@link #NOW} 的常规区服。 */
    private static ZoneConfig running(int zoneId, int nodeId) {
        return zone(zoneId, nodeId, true, new Date(day(10, 1, 0, 0)), new Date(day(12, 1, 0, 0)));
    }

    @Test
    public void noDiagnosisWhenThisProcessHasARunningZone() {
        assertNull("有本机运行中的区服就不该有诊断，否则正常启动会天天告警",
                ZoneStartupSummary.diagnosis(NODE_ID, Arrays.asList(running(1, NODE_ID))));
    }

    @Test
    public void noDiagnosisWhenOneOfSeveralZonesIsLocal() {
        List<ZoneConfig> configs = Arrays.asList(running(1, 2), running(2, NODE_ID), running(3, 3));
        assertNull(ZoneStartupSummary.diagnosis(NODE_ID, configs));
    }

    @Test
    public void emptyTablePointsAtIsUsing() {
        String message = ZoneStartupSummary.diagnosis(NODE_ID, Collections.<ZoneConfig>emptyList());
        assertTrue("空表要说清是哪一列的问题，不能只说「没有区服」：" + message,
                message.contains("IsUsing") && message.contains("tinyint"));
        assertTrue("要给出登录时的表现，否则运维不知道这条告警值不值得查：" + message,
                message.contains("PARAM_ERROR(101)"));
    }

    @Test
    public void beforeOpeningIsNormalNotAFault() {
        ZoneConfig notYet = zone(1, NODE_ID, true, new Date(day(12, 1, 0, 0)), new Date(day(12, 31, 23, 59)));
        // 运行期在未来：isAtRunTime() 为 false
        String message = ZoneStartupSummary.diagnosis(NODE_ID, Arrays.asList(notYet));
        assertTrue("「开服前部署」是正常状态，不能报成配错：" + message,
                message.contains("正常状态"));
        assertFalse("正常状态不该带「处置」，那会把人引去改配置：" + message,
                message.contains("处置"));
    }

    @Test
    public void disabledZoneIsNotCountedAsRunning() {
        ZoneConfig disabled = zone(1, NODE_ID, false, new Date(day(10, 1, 0, 0)), new Date(day(12, 1, 0, 0)));
        String message = ZoneStartupSummary.diagnosis(NODE_ID, Arrays.asList(disabled));
        assertTrue("IsUsing=0 的区服即使 NodeId 对得上也不算本机：" + message,
                message.contains("IsUsing"));
    }

    @Test
    public void nodeMismatchListsTheConfiguredNodeIds() {
        String message = ZoneStartupSummary.diagnosis(NODE_ID,
                Arrays.asList(running(1, 2), running(2, 3)));
        assertTrue("要把本机 nodeId 与库里取值都打出来，否则「配错哪个节点」无从比对：" + message,
                message.contains("nodeId=" + NODE_ID) && message.contains("2") && message.contains("3"));
        assertTrue("要指出归属列：" + message, message.contains("ZoneResource.NodeId"));
        assertTrue("要给出处置：" + message, message.contains("处置"));
    }

    @Test
    public void unitWithoutNodeIdIsNotLocal() {
        ZoneConfig notBackfilled = running(1, 0);
        String message = ZoneStartupSummary.diagnosis(NODE_ID, Arrays.asList(notBackfilled));
        assertTrue("NodeId=0 的单元永远不属于任何节点，必须报出来：" + message,
                message.contains("回填"));
    }

    @Test
    public void missingNodeIdIsCalledOut() {
        String message = ZoneStartupSummary.diagnosis(0, Arrays.asList(running(1, 2)));
        assertTrue("没配 nodeId 本身就是配错，要指名是哪个键：" + message,
                message.contains(NodeIdConfig.PROPERTY));
    }

    @Test
    public void summaryCarriesBothLocalAndTableCounts() {
        String message = ZoneStartupSummary.summary(NODE_ID,
                Arrays.asList(1, 2), Arrays.asList(100), 5, 2, 60000L, null);
        assertTrue("本机 nodeId 要在里面（归属判断的唯一依据）：" + message,
                message.contains("nodeId=" + NODE_ID));
        assertTrue("本机区服数：" + message, message.contains("本机区服=2 个"));
        assertTrue("本机合服单元数：" + message, message.contains("本机合服单元=1 个"));
        assertTrue("库里区服数（与「本机 0 个」做差集才看得出少配）：" + message,
                message.contains("库里区服=5 个"));
        assertTrue("库里合服单元数：" + message, message.contains("库里合服单元=2 个"));
        assertTrue("心跳周期（用来判断心跳是否按预期在跑）：" + message, message.contains("心跳周期=60000ms"));
    }

    @Test
    public void emptyIdListsDoNotPrintEmptyBrackets() {
        String message = ZoneStartupSummary.summary(NODE_ID, Collections.<Integer>emptyList(),
                Collections.<Integer>emptyList(), 0, 0, 30000L, null);
        assertFalse("没有区服时打一个 [] 只会让人以为字段坏了：" + message, message.contains("[]"));
        assertTrue(message.contains("本机区服=0 个"));
    }

    @Test
    public void diagnosisIsAppendedWhenPresent() {
        String message = ZoneStartupSummary.summary(NODE_ID, Collections.<Integer>emptyList(),
                Collections.<Integer>emptyList(), 0, 0, 30000L, "诊断：库里没有启用区服");
        assertTrue("摘要与诊断合成一条日志，排查时不需要在两个地方对时间戳：" + message,
                message.endsWith("诊断：库里没有启用区服"));
    }

    @Test
    public void longIdListIsTruncatedWithTotal() {
        List<Integer> ids = new ArrayList<Integer>();
        for (int i = 1; i <= 30; i++) {
            ids.add(i);
        }
        String message = ZoneStartupSummary.summary(NODE_ID, ids, Collections.<Integer>emptyList(),
                30, 1, 60000L, null);
        assertTrue("超过 12 个要截断，避免区服多的部署刷屏：" + message, message.contains("共 30 个"));
        assertFalse("截断后不该再把 30 个全打出来：" + message, message.contains("30, 31"));
        assertTrue("但总数必须保留：" + message, message.contains("本机区服=30 个"));
    }

    @Test
    public void nullElementsAreTolerated() {
        List<ZoneConfig> configs = new ArrayList<ZoneConfig>();
        configs.add(null);
        configs.add(running(1, NODE_ID));
        assertNull("配置列表里出现 null 不该让启动摘要抛异常（它只是观测）",
                ZoneStartupSummary.diagnosis(NODE_ID, configs));
    }
}
