package com.zyd.game.gameserver.zone;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.List;

import org.junit.Test;
import org.slf4j.LoggerFactory;

import com.zyd.game.gameserver.zone.config.ZoneConfig;
import com.zyd.game.gameserver.zone.config.ZoneConfigSource;
import com.zyd.game.gameserver.zone.config.ZoneMergeRecord;
import com.zyd.game.gameserver.zone.config.ZoneMergeRecordDiff;
import com.zyd.game.gameserver.zone.config.ZoneResourceConfig;
import com.zyd.game.gameserver.zone.config.ZoneUserIdCodec;

/**
 * {@link ZoneRuntimeCoordinator} 的差异计算与生命周期（纯逻辑，不连库）。
 *
 * <h2>为什么值得单独测</h2>
 * 协调者做的是"把配置集合与运行集合求差并执行" —— 算错的两个方向都很糟：
 * <ul>
 *   <li>该删的没删：旧区服对象留在索引里，玩家会被路由到"已下线"的服；</li>
 *   <li>该留的删了：一次热更把在线的服全部踢掉（配置明明没变）。</li>
 * </ul>
 * 两条都不报错，只在结果上体现。
 *
 * <h2>钉住的七条</h2>
 * <ol>
 *   <li>首次加载：区服先就绪、单元整批就绪在后（回调顺序 ready → unitReady）；</li>
 *   <li><b>配置一致时对象保留</b>（同一实例），不发任何通知，不重建；</li>
 *   <li>配置变化（例如在线上限）→ 先销毁再创建，且新实例 ≠ 老实例；</li>
 *   <li>配置里删掉的区服 → 被销毁并从索引里消失；</li>
 *   <li><b>销毁顺序</b>：{@code onUnitWillDestroy} 到达时单元<b>仍在</b>索引里（定时任务据此停止），
 *       {@code onZoneDestroyed} 到达时区服<b>已摘出</b>索引（默认区服重选依赖这一点）；</li>
 *   <li>加载轮数只统计<b>成功</b>的轮次（失败轮会打 ERROR，两者必须能分开读）；</li>
 *   <li>配置来源返回 {@code null} 必须抛 —— 静默当成空列表会让所有区服被销毁。</li>
 * </ol>
 *
 * <h2>敏感性（1:1）</h2>
 * 把 {@link ZoneRuntimeCoordinator} 里"一致就保留"的分支改成"一致也重建" →
 * {@link #consistentConfigKeepsTheSameInstance()} 红。
 */
public class ZoneRuntimeCoordinatorTest {

    private static final long T0 = 1_700_000_000_000L;

    /** 可控的配置来源：用例直接换 {@link #zones}。 */
    private static final class FakeSource implements ZoneConfigSource {

        private List<ZoneConfig> zones = Collections.emptyList();

        private List<ZoneMergeRecord> mergeRecords = Collections.emptyList();

        private java.util.Map<Integer, java.util.Date> openTimes = Collections.emptyMap();

        @Override
        public List<ZoneConfig> loadZoneConfigList(boolean ignoreNotUsing) {
            return zones;
        }

        @Override
        public List<ZoneMergeRecord> loadZoneMergeRecordList() {
            return mergeRecords;
        }

        @Override
        public java.util.Map<Integer, java.util.Date> loadZoneOpenTimeMap() {
            return openTimes;
        }
    }

    /** 记录生命周期回调顺序。 */
    private static final class RecordingListener implements ZoneLifecycleListener {

        private final List<String> events = new ArrayList<String>();

        @Override
        public void onZoneReady(Zone zone) {
            events.add("ready:" + zone.getZoneId());
        }

        @Override
        public void onZoneDestroyed(Zone zone) {
            events.add("destroyed:" + zone.getZoneId());
        }

        @Override
        public void onUnitReady(ZoneResource unit) {
            events.add("unitReady:" + unit.getZoneResourceId());
        }

        @Override
        public void onUnitWillDestroy(ZoneResource unit) {
            events.add("unitWillDestroy:" + unit.getZoneResourceId());
        }
    }

    private static ZoneConfig zone(int zoneId, int resourceId, int maxOnline) {
        return new ZoneConfig(zoneId, "s" + zoneId, 0, resourceId, new Date(T0), true, false,
                0, 1000, maxOnline, new Date(0L), new Date(4_000_000_000_000L),
                new Date(0L), new Date(4_000_000_000_000L),
                "", "", new Date(T0),
                Collections.<String>emptySet(), 0);
    }

    private static ZoneResourceConfig resource(int id, ZoneConfig... zones) {
        ZoneResourceConfig config = new ZoneResourceConfig(id, "zone_db_" + id, "cache_redis1", null);
        for (ZoneConfig zone : zones) {
            config.addZoneConfig(zone);
        }
        return config;
    }

    /** 造一份"一个单元两个服"的配置。 */
    private static void twoZones(FakeSource source, int maxOnline) {
        twoZonesWithMergeRecords(source, maxOnline, null);
    }

    /** 造一份"一个单元两个服"的配置，并把合服记录带进单元配置（模拟生产里 ZoneLoader 的装配）。 */
    private static void twoZonesWithMergeRecords(FakeSource source, int maxOnline,
                                                  List<ZoneMergeRecord> mergeRecords) {
        ZoneConfig zone7 = zone(7, 70, maxOnline);
        ZoneConfig zone8 = zone(8, 70, maxOnline);
        ZoneResourceConfig unit = new ZoneResourceConfig(70, "zone_db_70", "cache_redis1", mergeRecords);
        unit.addZoneConfig(zone7);
        unit.addZoneConfig(zone8);
        source.zones = Arrays.asList(zone7, zone8);
    }

    private static ZoneRuntimeCoordinator coordinator(FakeSource source, ZoneLifecycleListener listener) {
        ZoneRuntimeCoordinator coordinator = new ZoneRuntimeCoordinator(
                LoggerFactory.getLogger(ZoneRuntimeCoordinatorTest.class), source, LocalZoneMatcher.acceptAll());
        coordinator.addLifecycleListener(listener);
        return coordinator;
    }

    @Test
    public void firstLoadCreatesZonesThenAnnouncesTheUnit() {
        FakeSource source = new FakeSource();
        twoZones(source, 5000);
        RecordingListener listener = new RecordingListener();
        ZoneRuntimeCoordinator coordinator = coordinator(source, listener);

        coordinator.init();

        assertEquals("两个区服", 2, coordinator.getZoneList().size());
        assertEquals("一个合服单元", 1, coordinator.getZoneResourceList().size());
        assertEquals(Arrays.asList(7, 8), coordinator.getZoneIdList());
        assertEquals("先逐服就绪、再整单元就绪（单元就绪时它下面的区服已可用）",
                Arrays.asList("ready:7", "ready:8", "unitReady:70"), listener.events);
        assertNotNull(coordinator.getZone(7));
        assertNotNull("按名字也查得到", coordinator.getZone("s7"));
        assertNotNull(coordinator.getZoneResource(70));
    }

    @Test
    public void loadRoundCountTracksSuccessfulRounds() {
        FakeSource source = new FakeSource();
        twoZones(source, 5000);
        ZoneRuntimeCoordinator coordinator = coordinator(source, new RecordingListener());

        assertEquals("还没加载过就是 0", 0L, coordinator.getLoadRoundCount());
        coordinator.init();
        assertEquals("首次加载算第 1 轮", 1L, coordinator.getLoadRoundCount());
        coordinator.loadZoneList();
        assertEquals("每成功一轮 +1 —— 这是「热更到底跑没跑」唯一的直接信号"
                + "（成功的轮次本来不打日志，配置没变时连通知都没有）", 2L, coordinator.getLoadRoundCount());
    }

    @Test
    public void failedRoundIsNotCounted() {
        FakeSource source = new FakeSource();
        twoZones(source, 5000);
        ZoneRuntimeCoordinator coordinator = coordinator(source, new RecordingListener());
        coordinator.init();

        source.zones = null;
        try {
            coordinator.loadZoneList();
            fail("配置来源返回 null 必须抛");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("配置来源返回 null"));
        }

        assertEquals("失败的那一轮不计数：否则「轮数在涨」会被误读成「热更正常」，"
                + "而实际每轮都在抛", 1L, coordinator.getLoadRoundCount());
    }

    @Test
    public void consistentConfigKeepsTheSameInstance() {
        FakeSource source = new FakeSource();
        twoZones(source, 5000);
        RecordingListener listener = new RecordingListener();
        ZoneRuntimeCoordinator coordinator = coordinator(source, listener);
        coordinator.init();
        Zone firstLoad = coordinator.getZone(7);
        ZoneResource firstResource = coordinator.getZoneResource(70);
        listener.events.clear();

        // 第二轮：内容完全一样（新对象，但 isConsistent 为 true）
        twoZones(source, 5000);
        coordinator.loadZoneList();

        assertSame("配置一致必须保留同一实例（否则一次热更等于全服重启）", firstLoad, coordinator.getZone(7));
        assertSame("单元同样保留", firstResource, coordinator.getZoneResource(70));
        assertTrue("完全一致的一轮不该有任何通知（没有变化就没有事件），实际=" + listener.events,
                listener.events.isEmpty());
        assertSame("保留的对象要换成新快照里的配置（否则读到的还是上一轮的对象）",
                source.zones.get(0), firstLoad.getZoneConfig());
    }

    @Test
    public void hotFieldsChangeWithoutRebuildingTheZone() {
        FakeSource source = new FakeSource();
        twoZones(source, 5000);
        RecordingListener listener = new RecordingListener();
        ZoneRuntimeCoordinator coordinator = coordinator(source, listener);
        coordinator.init();
        Zone before = coordinator.getZone(7);
        listener.events.clear();

        twoZones(source, 6000); // 在线上限变了（热可变字段）
        coordinator.loadZoneList();

        assertSame("热可变字段（在线上限）不该重建：重建会踢光在线玩家", before, coordinator.getZone(7));
        assertEquals("新值要立刻可读（配置引用已换成新快照里的那一份）",
                6000, before.getZoneConfig().getMaxOnlineCount());
        assertTrue("零踢人的一轮不该有任何通知，实际=" + listener.events, listener.events.isEmpty());
    }

    @Test
    public void zoneRenameKeepsTheInstanceAndUpdatesTheNameIndex() {
        FakeSource source = new FakeSource();
        twoZones(source, 5000);
        ZoneRuntimeCoordinator coordinator = coordinator(source, new RecordingListener());
        coordinator.init();
        Zone before = coordinator.getZone(7);

        ZoneConfig renamed7 = new ZoneConfig(7, "renamed-7", 0, 70, new Date(T0), true, false,
                0, 1000, 5000, new Date(0L), new Date(4_000_000_000_000L),
                new Date(0L), new Date(4_000_000_000_000L),
                "", "", new Date(T0),
                Collections.<String>emptySet(), 0);
        ZoneConfig zone8 = zone(8, 70, 5000);
        resource(70, renamed7, zone8);
        source.zones = Arrays.asList(renamed7, zone8);
        coordinator.loadZoneList();

        assertSame("区名是热可变字段：改名不重建", before, coordinator.getZone(7));
        assertSame("按新名字查得到", before, coordinator.getZone("renamed-7"));
        assertNull("旧名字必须从索引里摘掉", coordinator.getZone("s7"));
    }

    @Test
    public void unitOwnershipChangeRebuildsTheUnitAndItsZones() {
        FakeSource source = new FakeSource();
        twoZones(source, 5000);
        RecordingListener listener = new RecordingListener();
        ZoneRuntimeCoordinator coordinator = coordinator(source, listener);
        coordinator.init();
        Zone beforeZone = coordinator.getZone(7);
        ZoneResource beforeUnit = coordinator.getZoneResource(70);
        listener.events.clear();

        // 归属节点变了（nodeId 0 → 2）= 换了数据归属，必须重建（否则同一个单元被两个进程各写一份）
        ZoneConfig zone7 = zone(7, 70, 5000);
        ZoneConfig zone8 = zone(8, 70, 5000);
        ZoneResourceConfig moved = new ZoneResourceConfig(70, "zone_db_70", "cache_redis1", null, 2);
        moved.addZoneConfig(zone7);
        moved.addZoneConfig(zone8);
        source.zones = Arrays.asList(zone7, zone8);
        coordinator.loadZoneList();

        assertFalse("单元换了归属节点必须重建", beforeUnit == coordinator.getZoneResource(70));
        assertFalse("单元重建时其下的区服也必须重建（否则它们还指着旧单元）",
                beforeZone == coordinator.getZone(7));
        assertTrue("重建要走一遍销毁 + 就绪，实际=" + listener.events,
                listener.events.contains("unitWillDestroy:70") && listener.events.contains("unitReady:70"));
    }

    @Test
    public void addingAMergeRecordDoesNotRebuildAnything() {
        FakeSource source = new FakeSource();
        twoZones(source, 5000);
        ZoneRuntimeCoordinator coordinator = coordinator(source, new RecordingListener());
        List<ZoneMergeRecordDiff> diffs = new ArrayList<ZoneMergeRecordDiff>();
        coordinator.addLifecycleListener(new ZoneLifecycleListener() {
            @Override
            public void onMergeRecordsChanged(ZoneMergeRecordDiff diff, List<ZoneMergeRecord> records) {
                diffs.add(diff);
            }
        });
        coordinator.init();
        Zone beforeZone = coordinator.getZone(7);
        ZoneResource beforeUnit = coordinator.getZoneResource(70);

        // 只补一条合服记录：真实归属没变，不该踢人（但仍要告警 + 回调）。
        // 注意配置必须整份重建 —— 生产里 ZoneLoader 会把合服记录带进新的 ZoneResourceConfig。
        source.mergeRecords = Collections.singletonList(mergeRecord("t1", 70));
        twoZonesWithMergeRecords(source, 5000, source.mergeRecords);
        coordinator.loadZoneList();

        assertSame("只补一条合服记录不该重建区服", beforeZone, coordinator.getZone(7));
        assertSame("单元同样保留", beforeUnit, coordinator.getZoneResource(70));
        assertTrue("变化仍要被报出来（否则运维不知道有人动了合服记录）",
                coordinator.getLastMergeRecordDiff().isChanged());
        assertEquals("活动模块仍要收到回调", 1, diffs.size());
        assertEquals("单元要能读到新的合服记录",
                1, beforeUnit.getZoneMergeRecordList().size());
    }

    @Test
    public void removedZoneIsDestroyedAndUnindexed() {
        FakeSource source = new FakeSource();
        twoZones(source, 5000);
        RecordingListener listener = new RecordingListener();
        ZoneRuntimeCoordinator coordinator = coordinator(source, listener);
        coordinator.init();

        ZoneConfig only7 = zone(7, 70, 5000);
        // 重新挂到同一个单元上（契约要求：配置来源返回前必须挂好单元）
        resource(70, only7);
        source.zones = Collections.singletonList(only7);
        coordinator.loadZoneList();

        assertEquals("只剩 7", Collections.singletonList(7), coordinator.getZoneIdList());
        assertNull("8 已从索引摘掉", coordinator.getZone(8));
        assertTrue("8 收到销毁通知", listener.events.contains("destroyed:8"));
    }

    @Test
    public void zoneIsUnindexedBeforeDestroyedNotification() {
        FakeSource source = new FakeSource();
        twoZones(source, 5000);
        final ZoneRuntimeCoordinator[] holder = new ZoneRuntimeCoordinator[1];
        final List<Zone> seenDuringDestroy = new ArrayList<Zone>();
        ZoneRuntimeCoordinator coordinator = new ZoneRuntimeCoordinator(
                LoggerFactory.getLogger(ZoneRuntimeCoordinatorTest.class), source, LocalZoneMatcher.acceptAll());
        holder[0] = coordinator;
        coordinator.addLifecycleListener(new ZoneLifecycleListener() {
            @Override
            public void onZoneDestroyed(Zone zone) {
                // 通知到达时该服必须已经不可达：默认区服重选依赖这一点 ——
                // 若还能查到它，重选会把"正在销毁的服"重新选成默认区服。
                seenDuringDestroy.add(holder[0].getZone(zone.getZoneId()));
            }
        });
        coordinator.init();

        source.zones = Collections.emptyList();
        coordinator.loadZoneList();

        assertEquals("两个服的销毁通知都到达", 2, seenDuringDestroy.size());
        assertNull("通知期间已经从索引摘掉", seenDuringDestroy.get(0));
    }

    @Test
    public void unitIsStillIndexedWhenItIsAboutToBeDestroyed() {
        FakeSource source = new FakeSource();
        twoZones(source, 5000);
        final ZoneRuntimeCoordinator[] holder = new ZoneRuntimeCoordinator[1];
        final List<ZoneResource> seenDuringWillDestroy = new ArrayList<ZoneResource>();
        ZoneRuntimeCoordinator coordinator = new ZoneRuntimeCoordinator(
                LoggerFactory.getLogger(ZoneRuntimeCoordinatorTest.class), source, LocalZoneMatcher.acceptAll());
        holder[0] = coordinator;
        coordinator.addLifecycleListener(new ZoneLifecycleListener() {
            @Override
            public void onUnitWillDestroy(ZoneResource unit) {
                // "即将销毁"通知期间单元仍在索引里：ZoneOpenDayScheduler 靠这个时点停掉定时任务，
                // 并且还要能读到它的 zoneResourceId。
                seenDuringWillDestroy.add(holder[0].getZoneResource(unit.getZoneResourceId()));
            }
        });
        coordinator.init();

        source.zones = Collections.emptyList();
        coordinator.loadZoneList();

        assertEquals("单元的销毁前通知到达一次", 1, seenDuringWillDestroy.size());
        assertNotNull("通知期间单元仍在索引里", seenDuringWillDestroy.get(0));
    }

    @Test
    public void nullConfigListFailsLoudly() {
        FakeSource source = new FakeSource();
        source.zones = null;
        ZoneRuntimeCoordinator coordinator = coordinator(source, new RecordingListener());
        try {
            coordinator.init();
            fail("配置来源返回 null 必须抛 —— 静默当成空列表会让所有区服被销毁");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("null"));
        }
    }

    @Test
    public void queryBeforeInitFailsLoudly() {
        ZoneRuntimeCoordinator coordinator = coordinator(new FakeSource(), new RecordingListener());
        try {
            coordinator.getZoneList();
            fail("未初始化就查询必须抛 —— 返回空列表会让\"一个服都没有\"看起来正常");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("尚未初始化"));
        }
    }

    @Test
    public void mergeRecordChangeIsReportedForTheAffectedUnit() {
        FakeSource source = new FakeSource();
        twoZones(source, 5000);
        ZoneRuntimeCoordinator coordinator = coordinator(source, new RecordingListener());
        coordinator.init();
        assertFalse("首轮没有旧记录可比，不应报变化",
                coordinator.getLastMergeRecordDiff().isChanged());

        source.mergeRecords = Collections.singletonList(mergeRecord("t1", 70));
        coordinator.loadZoneList();

        assertTrue("合服记录变化必须被报出来（否则整单元重建踢人是静默的）",
                coordinator.getLastMergeRecordDiff().isChanged());
        assertEquals(Collections.singletonList(70),
                coordinator.getLastMergeRecordDiff().affectedTargetResourceIds());
    }

    private static ZoneMergeRecord mergeRecord(String task, int toZoneRId) {
        return new ZoneMergeRecord(task, new Date(T0), Arrays.asList(60), toZoneRId,
                Arrays.asList(7), Arrays.asList(1), true);
    }

    @Test
    public void zoneOpenTimeIsRetainedForMergedAwayZones() {
        FakeSource source = new FakeSource();
        twoZones(source, 5000);
        // 7 是活着的区服；1 是已被合掉、不再出现在配置里的老区 —— 它的开服时间仍要能查。
        source.openTimes = java.util.Map.of(7, new Date(T0), 1, new Date(T0 - 86_400_000L));
        ZoneRuntimeCoordinator coordinator = coordinator(source, new RecordingListener());
        coordinator.init();

        assertEquals("活着的区服", new Date(T0), coordinator.snapshot().openTimeOf(7));
        assertNotNull("已被合掉的老区也要能查到开服时间", coordinator.snapshot().openTimeOf(1));
        assertNull("不存在的区服返回 null", coordinator.snapshot().openTimeOf(404));
        assertEquals("开服当天算第 1 天", 1, coordinator.snapshot().openDaysOf(7, T0));
        assertEquals("老区按自己的开服时间算天数（比目标区早一天 → 第 2 天）",
                2, coordinator.snapshot().openDaysOf(1, T0));
    }

    @Test
    public void mergeRecordChangeNotifiesListenersOnce() {
        FakeSource source = new FakeSource();
        twoZones(source, 5000);
        ZoneRuntimeCoordinator coordinator = coordinator(source, new RecordingListener());
        List<ZoneMergeRecordDiff> diffs = new ArrayList<ZoneMergeRecordDiff>();
        coordinator.addLifecycleListener(new ZoneLifecycleListener() {
            @Override
            public void onMergeRecordsChanged(ZoneMergeRecordDiff diff, List<ZoneMergeRecord> records) {
                diffs.add(diff);
            }
        });
        coordinator.init();
        assertTrue("首次加载不回调", diffs.isEmpty());

        source.mergeRecords = Collections.singletonList(mergeRecord("t1", 70));
        coordinator.loadZoneList();

        assertEquals("变化时回调一次", 1, diffs.size());
        assertTrue(diffs.get(0).isChanged());
        assertEquals(Collections.singletonList(70), diffs.get(0).affectedTargetResourceIds());
    }

    @Test
    public void throwingMergeListenerDoesNotBreakTheLoadRound() {
        FakeSource source = new FakeSource();
        twoZones(source, 5000);
        ZoneRuntimeCoordinator coordinator = coordinator(source, new RecordingListener());
        coordinator.addLifecycleListener(new ZoneLifecycleListener() {
            @Override
            public void onMergeRecordsChanged(ZoneMergeRecordDiff diff, List<ZoneMergeRecord> records) {
                throw new IllegalStateException("boom");
            }
        });
        coordinator.init();

        source.mergeRecords = Collections.singletonList(mergeRecord("t1", 70));
        coordinator.loadZoneList(); // 监听器抛异常不应让本轮加载失败

        assertEquals("监听器抛异常不影响整轮加载", 2L, coordinator.getLoadRoundCount());
    }

    @Test
    public void brokenRoundKeepsThePreviousSnapshot() {
        FakeSource source = new FakeSource();
        twoZones(source, 5000);
        ZoneRuntimeCoordinator coordinator = coordinator(source, new RecordingListener());
        coordinator.init();
        Zone zone7 = coordinator.getZone(7);
        Zone zone8 = coordinator.getZone(8);
        assertEquals("前置：7 服玩家落在单元 70",
                70, coordinator.snapshot().unitIdOfUser(ZoneUserIdCodec.encode(7, 1)).getAsInt());

        // 让 7 服引用一个没有挂单元的对象 → 快照装配期抛（坏配置必须让这一轮失败）
        ZoneConfig orphan = zone(7, 70, 5000);
        ZoneConfig orphan8 = zone(8, 70, 5000);
        source.zones = Arrays.asList(orphan, orphan8);
        try {
            coordinator.loadZoneList();
            fail("区服没有挂合服单元必须让这一轮失败，而不是静默跳过（那会「少一个服」且没人知道）");
        } catch (IllegalStateException expected) {
            assertTrue("消息要带 zoneId：" + expected.getMessage(), expected.getMessage().contains("zoneId=7"));
        }

        assertSame("坏配置不该动运行期对象", zone7, coordinator.getZone(7));
        assertSame(zone8, coordinator.getZone(8));
        assertEquals("失败的一轮保留上一版快照",
                70, coordinator.snapshot().unitIdOfUser(ZoneUserIdCodec.encode(7, 1)).getAsInt());
        assertEquals("失败的那一轮不计数", 1L, coordinator.getLoadRoundCount());
    }

    @Test
    public void destroyIsIdempotentAndUnloadsEverything() {
        FakeSource source = new FakeSource();
        twoZones(source, 5000);
        ZoneRuntimeCoordinator coordinator = coordinator(source, new RecordingListener());
        coordinator.init();

        coordinator.destroy();
        coordinator.destroy();

        assertEquals("销毁后列表为空", 0, coordinator.getZoneList().size());
        assertEquals(0, coordinator.getZoneResourceList().size());
        try {
            coordinator.loadZoneList();
            fail("销毁后不能再加载");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("已销毁"));
        }
    }
}
