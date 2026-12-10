package com.zyd.game.gameserver.zone.config;

import org.junit.Test;

import java.util.Arrays;
import java.util.Date;
import java.util.LinkedHashSet;

import static org.junit.Assert.*;

/**
 * {@link ZoneConfig} 的口径（纯逻辑，不连库）。
 *
 * <h2>为什么值得单独测</h2>
 * 两个"静默算错"的口径都在这里：<b>开服天数以 08:00 跨天</b>、
 * <b>是否在运行期/展示期用库时间而不是本机时钟</b>。
 * 算错的表现是"活动提前一天开/关""灰度机器认为自己在运行期而别人认为不在"，都不会抛异常。
 *
 * <h2>为什么这里不再有 host:port 的用例</h2>
 * 归属判断已从 {@code HostPort4MainServer}（逐字比较 host:port）改为
 * {@code ZoneResource.NodeId}（见 {@code LocalZoneMatcher#byNodeId}）。
 * 区服行不再携带地址，地址在资源库 {@code nodeconfig}（{@link NodeDirectory}）——
 * 继续在这里测「按用途取 host:port」只会让旧模型看起来还活着。
 *
 * <h2>敏感性（1:1）</h2>
 * 把 {@link ZoneOpenDays} 里的 08:00 跨天判断去掉 → {@link #openDaysUsesTheEightOClockBoundary()} 红；改回即绿。
 */
public class ZoneConfigTest {

    private static final long HOUR = 60L * 60 * 1000;

    /** 2026-11-01 00:00:00（本机时区）。 */
    private static long day(int month, int dayOfMonth, int hour, int minute) {
        java.util.Calendar calendar = java.util.Calendar.getInstance();
        calendar.clear();
        calendar.set(2026, month - 1, dayOfMonth, hour, minute, 0);
        return calendar.getTimeInMillis();
    }

    private static ZoneConfig config(long openMs, long nowMs,
                                     boolean using, long runStartMs, long runEndMs,
                                     int maxOnlineCount, int displayId) {
        return new ZoneConfig(7, "s7", displayId, 70, new Date(openMs), using, false, 0, 1000,
                maxOnlineCount,
                new Date(day(1, 1, 0, 0)), new Date(day(12, 31, 0, 0)),
                new Date(runStartMs), new Date(runEndMs),
                "", "", new Date(nowMs),
                new LinkedHashSet<String>(Arrays.asList("t1", "t2")), 3);
    }

    private static ZoneConfig simple(long openMs, long nowMs) {
        return config(openMs, nowMs, true, day(10, 1, 0, 0), day(12, 1, 0, 0), 5000, 0);
    }

    @Test
    public void openDaysUsesTheEightOClockBoundary() {
        long open = day(11, 1, 9, 0);
        ZoneConfig config = simple(open, day(11, 1, 9, 0));

        assertEquals("开服当天 10:00 算第 1 天", 1, config.getOpenDays(day(11, 1, 10, 0)));
        assertEquals("次日 07:59 仍是第 1 天（08:00 之前算前一天）", 1, config.getOpenDays(day(11, 2, 7, 59)));
        assertEquals("次日 08:00 起算第 2 天", 2, config.getOpenDays(day(11, 2, 8, 0)));
        assertEquals("第 3 天 08:00 之后", 3, config.getOpenDays(day(11, 3, 12, 0)));
        assertEquals("开服之前返回 0，不返回负数", 0, config.getOpenDays(day(10, 30, 12, 0)));
    }

    @Test
    public void openingBeforeTheBoundaryCountsThePreviousServerDay() {
        // 11-01 05:00 开服：05:00 早于 08:00，所以它的"服务器日"是 10-31
        ZoneConfig config = simple(day(11, 1, 5, 0), day(11, 1, 5, 0));
        assertEquals("开服当天 09:00 已经是第 2 天（因为开服时刻落在上一服务器日）",
                2, config.getOpenDays(day(11, 1, 9, 0)));
    }

    @Test
    public void displayIdFallsBackToZoneId() {
        ZoneConfig withoutDisplayId = simple(day(11, 1, 9, 0), day(11, 1, 9, 0));
        assertEquals("库里没配（0）时回落到 zoneId", 7, withoutDisplayId.getZoneDisplayId());
        assertEquals("带默认值的重载也用默认值", 99, withoutDisplayId.getZoneDisplayId(99));

        ZoneConfig withDisplayId = config(day(11, 1, 9, 0), day(11, 1, 9, 0),
                true, day(10, 1, 0, 0), day(12, 1, 0, 0), 5000, 8);
        assertEquals(8, withDisplayId.getZoneDisplayId());
        assertEquals("配了就用配的，不回落", 8, withDisplayId.getZoneDisplayId(99));
    }

    @Test
    public void runAndDisplayWindowsUseTheConfiguredDatabaseTime() {
        long runStart = day(10, 1, 0, 0);
        long runEnd = day(12, 1, 0, 0);

        ZoneConfig inWindow = config(day(11, 1, 9, 0), day(11, 15, 12, 0),
                true, runStart, runEnd, 5000, 0);
        assertTrue("库时间落在运行期内", inWindow.isAtRunTime());
        assertTrue("库时间落在展示期内", inWindow.isDisplayTime());

        ZoneConfig outOfWindow = config(day(11, 1, 9, 0), day(12, 2, 0, 0),
                true, runStart, runEnd, 5000, 0);
        assertFalse("库时间超出运行期", outOfWindow.isAtRunTime());

        ZoneConfig notUsing = config(day(11, 1, 9, 0), day(11, 15, 12, 0),
                false, runStart, runEnd, 5000, 0);
        assertFalse("IsUsing=0 时任何时间都不在运行期", notUsing.isAtRunTime());
    }

    @Test
    public void structuralConsistencyIgnoresHotChangeableFields() {
        ZoneConfig one = simple(day(11, 1, 9, 0), day(11, 1, 9, 0));

        ZoneConfig differentMaxOnline = config(day(11, 1, 9, 0), day(11, 1, 9, 0),
                true, day(10, 1, 0, 0), day(12, 1, 0, 0), 6000, 0);
        assertTrue("在线人数上限是热可变字段", one.isStructurallyConsistent(differentMaxOnline));

        ZoneConfig differentDisplayId = config(day(11, 1, 9, 0), day(11, 1, 9, 0),
                true, day(10, 1, 0, 0), day(12, 1, 0, 0), 5000, 9);
        assertTrue("展示编号是热可变字段", one.isStructurallyConsistent(differentDisplayId));

        assertFalse("null 不算一致", one.isStructurallyConsistent(null));
        assertTrue("自己和自己一致", one.isStructurallyConsistent(one));
    }

    @Test
    public void structuralConsistencyCatchesOwnershipChanges() {
        ZoneConfig base = simple(day(11, 1, 9, 0), day(11, 1, 9, 0));

        ZoneConfig otherResource = new ZoneConfig(7, "s7", 0, 80, new Date(day(11, 1, 9, 0)), true, false, 0, 1000,
                5000, new Date(day(1, 1, 0, 0)), new Date(day(12, 31, 0, 0)),
                new Date(day(10, 1, 0, 0)), new Date(day(12, 1, 0, 0)),
                "", "", new Date(day(11, 1, 9, 0)),
                new LinkedHashSet<String>(Arrays.asList("t1", "t2")), 3);
        assertFalse("换了合服单元 = 换了数据归属，必须重建", base.isStructurallyConsistent(otherResource));

        ZoneConfig stopped = config(day(11, 1, 9, 0), day(12, 2, 0, 0),
                true, day(10, 1, 0, 0), day(12, 1, 0, 0), 5000, 0);
        assertFalse("运行期开关变了（停服/开服）必须重建", base.isStructurallyConsistent(stopped));

        ZoneConfig differentZoneId = new ZoneConfig(8, "s8", 0, 70, new Date(day(11, 1, 9, 0)), true, false, 0, 1000,
                5000, new Date(day(1, 1, 0, 0)), new Date(day(12, 31, 0, 0)),
                new Date(day(10, 1, 0, 0)), new Date(day(12, 1, 0, 0)),
                "", "", new Date(day(11, 1, 9, 0)),
                new LinkedHashSet<String>(Arrays.asList("t1", "t2")), 3);
        assertFalse("不同区服本来就不该比成一致", base.isStructurallyConsistent(differentZoneId));
    }

    @Test
    public void structuralConsistencyCatchesUserDbAliasChanges() {
        ZoneConfig base = simple(day(11, 1, 9, 0), day(11, 1, 9, 0));
        ZoneConfig withAlias = new ZoneConfig(7, "s7", 0, 70, new Date(day(11, 1, 9, 0)), true, false,
                0, 1000, 5000, new Date(day(1, 1, 0, 0)), new Date(day(12, 31, 0, 0)),
                new Date(day(10, 1, 0, 0)), new Date(day(12, 1, 0, 0)),
                "", "", new Date(day(11, 1, 9, 0)),
                new LinkedHashSet<String>(Arrays.asList("t1", "t2")), 3, "user_shared");
        assertFalse("玩家库别名变了 = 换了数据落点，必须重建", base.isStructurallyConsistent(withAlias));
        assertEquals("没覆写时是 null（默认命名只在 UserDbRouteTable 一处生成）",
                null, base.getUserDbAlias());
        assertEquals("user_shared", withAlias.getUserDbAlias());
    }

    @Test
    public void tagsAreReadOnlyAndBatchIdIsExposed() {
        ZoneConfig config = simple(day(11, 1, 9, 0), day(11, 1, 9, 0));
        assertEquals(new LinkedHashSet<String>(Arrays.asList("t1", "t2")), config.getTags());
        try {
            config.getTags().add("t3");
            fail("标签集合必须只读");
        } catch (UnsupportedOperationException expected) {
            // 预期
        }
        assertEquals(3, config.getBatchId());
        assertTrue(config.toString().contains("zoneId=7"));
    }

    @Test
    public void openDateIsTruncatedToDay() {
        ZoneConfig config = simple(day(11, 1, 9, 30), day(11, 1, 9, 30));
        java.util.Calendar calendar = java.util.Calendar.getInstance();
        calendar.setTime(config.getOpenDate());
        assertEquals(0, calendar.get(java.util.Calendar.HOUR_OF_DAY));
        assertEquals(0, calendar.get(java.util.Calendar.MINUTE));
        assertEquals(1, calendar.get(java.util.Calendar.DAY_OF_MONTH));
    }
}
