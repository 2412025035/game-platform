package com.zyd.game.gameserver.zone;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.List;

import org.junit.After;
import org.junit.Test;

import com.zyd.game.gameserver.zone.config.NodeDirectory;
import com.zyd.game.gameserver.zone.config.ZoneConfig;
import com.zyd.game.gameserver.zone.config.ZoneUserIdCodec;
import com.zyd.game.gameserver.zone.config.ZoneConfigSource;
import com.zyd.game.gameserver.zone.config.ZoneMergeRecord;
import com.zyd.game.gameserver.zone.config.ZoneResourceConfig;

/**
 * {@link ZoneService} 的唯一门面语义：<b>直接版</b>（没起来就抛）与 <b>Silently 版</b>（返回 null / 空）。
 *
 * <h2>为什么两套都要有、都要测</h2>
 * 业务侧分两类调用者：
 * <ul>
 *   <li>启动期之后的正常路径 —— 管理者没起来就是<b>真缺陷</b>，必须抛。
 *       若静默返回空列表，"一个服都没有"看起来像正常状态，问题会被推后到"登录全失败"才暴露；</li>
 *   <li>可能早于区服加载的路径（手工探针、关服清理）—— 必须能拿到 null 而不炸。</li>
 * </ul>
 * 两条混用（全部用 Silently）是最坏情况：真缺陷变成"查不到服"，而查不到服在很多路径上等价于"这个服不存在"。
 *
 * <h2>用例隔离</h2>
 * {@code ZoneService.instance} 是进程级单例，所以每个用例结束都 {@link ZoneService#destroy()}
 * —— 否则下一个用例会看到上一个留下的管理者，断言随执行顺序变化（那种飘红最难查）。
 *
 * <h2>用例接缝</h2>
 * 生产走 {@code ZoneService.init()}（要连库），用例走包内可见的
 * {@link ZoneService#installManagerForTest(ZoneManager)}，只初始化全局部分（不启热更/心跳）。
 * 归属判定用 {@link LocalZoneMatcher#acceptAll()}，避免读部署配置 {@code msConfig.xml}。
 *
 * <h2>敏感性（1:1）</h2>
 * 把 {@link ZoneService} 的 {@code requireManager()} 抛异常改成返回一个空管理者 →
 * {@link #queryBeforeInitFailsLoudly()} 红。
 */
public class ZoneServiceTest {

    private static final long T0 = 1_700_000_000_000L;

    @After
    public void tearDown() {
        ZoneService.instance.destroy();
    }

    private static ZoneConfig zone(int zoneId, int resourceId) {
        return new ZoneConfig(zoneId, "s" + zoneId, 0, resourceId, new Date(T0), true, false,
                0, 1000, 5000, new Date(0L), new Date(4_000_000_000_000L),
                new Date(0L), new Date(4_000_000_000_000L),
                "", "", new Date(T0), Collections.<String>emptySet(), 0);
    }

    /** 节点 1 发布的地址（归属看 NodeId，地址在节点目录里）。 */
    private static final String NODE_TCP_HOST_PORT = "10.0.0.1:9000";

    private static NodeDirectory nodeDirectory() {
        return NodeDirectory.of(Collections.singletonMap(Integer.valueOf(1),
                new NodeDirectory.Node(1, NODE_TCP_HOST_PORT, "10.0.0.1:9001")));
    }

    private static ZoneConfigSource source(ZoneConfig... zones) {
        ZoneResourceConfig resource = new ZoneResourceConfig(70, "zone_db_70", "cache_redis1", null, 1);
        for (ZoneConfig zone : zones) {
            resource.addZoneConfig(zone);
        }
        return new ZoneConfigSource() {
            @Override
            public List<ZoneConfig> loadZoneConfigList(boolean ignoreNotUsing) {
                return new ArrayList<ZoneConfig>(Arrays.asList(zones));
            }

            @Override
            public NodeDirectory loadNodeDirectory() {
                return nodeDirectory();
            }
        };
    }

    /** 装一个只初始化全局部分的管理者（生产走 {@link ZoneService#init()}）。 */
    private static void install(ZoneConfigSource source) {
        install(source, LocalZoneMatcher.acceptAll());
    }

    private static void install(ZoneConfigSource source, LocalZoneMatcher matcher) {
        ZoneService.instance.installManagerForTest(new ZoneManager(source, null, matcher));
    }

    /** 带合服记录的配置来源（{@link ZoneConfigSource#loadZoneMergeRecordList()} 不再是默认空列表）。 */
    private static ZoneConfigSource sourceWithMerge(List<ZoneMergeRecord> records, ZoneConfig... zones) {
        ZoneResourceConfig resource = new ZoneResourceConfig(70, "zone_db_70", "cache_redis1", records);
        for (ZoneConfig zone : zones) {
            resource.addZoneConfig(zone);
        }
        return new ZoneConfigSource() {
            @Override
            public List<ZoneConfig> loadZoneConfigList(boolean ignoreNotUsing) {
                return new ArrayList<ZoneConfig>(Arrays.asList(zones));
            }

            @Override
            public List<ZoneMergeRecord> loadZoneMergeRecordList() {
                return records;
            }
        };
    }

    /** 带开服时间映射的配置来源（含已合掉的老区）。 */
    private static ZoneConfigSource sourceWithOpenTimes(java.util.Map<Integer, Date> openTimes,
                                                        ZoneConfig... zones) {
        ZoneResourceConfig resource = new ZoneResourceConfig(70, "zone_db_70", "cache_redis1", null);
        for (ZoneConfig zone : zones) {
            resource.addZoneConfig(zone);
        }
        return new ZoneConfigSource() {
            @Override
            public List<ZoneConfig> loadZoneConfigList(boolean ignoreNotUsing) {
                return new ArrayList<ZoneConfig>(Arrays.asList(zones));
            }

            @Override
            public java.util.Map<Integer, Date> loadZoneOpenTimeMap() {
                return openTimes;
            }
        };
    }

    @Test
    public void queryBeforeInitFailsLoudly() {
        try {
            ZoneService.instance.getZoneByUserId(7L);
            fail("未初始化就查询必须抛 —— 返回空/ null 会让\"一个服都没有\"看起来正常");
        } catch (IllegalStateException expected) {
            assertTrue("消息要指名先跑哪一步：" + expected.getMessage(),
                    expected.getMessage().contains("ZoneService.init"));
        }
        try {
            ZoneService.instance.getZone(7);
            fail("同上");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("ZoneService.init"));
        }
    }

    @Test
    public void silentlyVersionsReturnNullOrEmptyBeforeInit() {
        assertNull("Silently 版允许早于初始化调用", ZoneService.instance.getZoneSilently(7));
        assertTrue(ZoneService.instance.getZoneResourceListSilently().isEmpty());
        assertNull(ZoneService.instance.getZoneResourceSilently(70));
        assertNull(ZoneService.instance.getZoneSilently(7));
        assertTrue(ZoneService.instance.getZoneResourceListSilently().isEmpty());
        assertNull(ZoneService.instance.getZoneResourceSilently(70));
    }

    @Test
    public void installThenQueryWorks() {
        install(source(zone(7, 70), zone(8, 70)));

        assertEquals(Collections.singletonList(70), ZoneService.instance.getZoneResourceIdList());
        assertNotNull(ZoneService.instance.getZone(7));
        assertNotNull("按名字也能查", ZoneService.instance.getZone("s7"));
        assertNotNull("按单元 id 也能查配置", ZoneService.instance.getZoneResourceConfig(70));
        assertEquals("按 zoneId 反查单元 id", 70, ZoneService.instance.getZoneResourceIdByZoneId(7, -1));
        assertEquals("按 userId 反查单元 id（7 服玩家 → 单元 70）", 70,
                ZoneService.instance.getZoneResourceIdByUserId(ZoneUserIdCodec.encode(7, 1), -1));
    }

    @Test
    public void missingLookupsFallBackToDefaultValues() {
        install(source(zone(7, 70)));

        assertEquals("查不到区服 → 默认值", -1, ZoneService.instance.getZoneResourceIdByZoneId(404, -1));
        assertEquals(-1, ZoneService.instance.getZoneDisplayIdByZoneId(404, -1));
        assertEquals("userId 不在任何单元里 → 默认值", -1,
                ZoneService.instance.getZoneResourceIdByUserId(1L, -1));
        assertNull("按 userId 反查区服查不到 → null", ZoneService.instance.getZoneByUserId(1L));
    }

    @Test
    public void belongHostPortHasThreeDistinctStates() {
        install(source(zone(7, 70)));

        ZoneService.BelongZoneHostPortResult exists =
                ZoneService.instance.getBelongFirstZoneHostPortInfoByUserId(ZoneUserIdCodec.encode(7, 1));
        assertEquals(ZoneService.BelongZoneHostPortResult.STATE_EXISTS, exists.state);
        assertEquals("10.0.0.1:9000", exists.hostPort);

        ZoneService.BelongZoneHostPortResult missing =
                ZoneService.instance.getBelongFirstZoneHostPortInfoByUserId(1L);
        assertEquals("查不到时必须与\"存在\"区分开（调用方据此决定重试还是报错）",
                ZoneService.BelongZoneHostPortResult.STATE_MAY_NOT_EXISTS, missing.state);
        assertEquals("", missing.hostPort);
    }

    @Test
    public void redirectResolvesOldZoneIdToTargetZoneInThisProcess() {
        ZoneMergeRecord record = new ZoneMergeRecord("t1", new Date(T0), Arrays.asList(60), 70,
                Arrays.asList(7), Arrays.asList(1, 2), true);
        install(sourceWithMerge(Collections.singletonList(record), zone(7, 70)));

        assertEquals("老区号 1 属于单元 60，已并入 70，应落到本进程上单元 70 的区服 7",
                Integer.valueOf(7), ZoneService.instance.resolveZoneIdAfterMerge(1));
        assertNull("不是被合掉的区号 → 不重定向",
                ZoneService.instance.resolveZoneIdAfterMerge(99));
        assertNull("已是目标区号 → 不需要重定向",
                ZoneService.instance.resolveZoneIdAfterMerge(7));
    }

    @Test
    public void redirectReturnsNullWhenTargetUnitHasNoLiveZoneInThisProcess() {
        ZoneMergeRecord record = new ZoneMergeRecord("t1", new Date(T0), Arrays.asList(60), 70,
                Arrays.asList(7), Arrays.asList(1), true);
        // 归属判定把所有区服都过滤掉：单元 70 在配置里，但本进程一个活着的区服都没有。
        install(sourceWithMerge(Collections.singletonList(record), zone(7, 70)),
                zoneConfig -> false);

        assertNull("目标单元在本进程没有活着的区服 → 不重定向（由调用方回明确的失败码）",
                ZoneService.instance.resolveZoneIdAfterMerge(1));
    }

    @Test
    public void zoneOpenTimeAndDaysAreExposedForMergedAwayZones() {
        install(sourceWithOpenTimes(Collections.singletonMap(1, new Date(T0)),
                zone(7, 70)));

        assertNotNull("老区 1 已不在配置里，但开服时间仍要能查",
                ZoneService.instance.getZoneOpenDateTimeGlobally(1));
        assertEquals("开服当天算第 1 天", 1,
                ZoneService.instance.getZoneOpenDaysByZoneIdGlobally(1, T0));
        assertNull("不存在的区服", ZoneService.instance.getZoneOpenDateTimeGlobally(404));
    }

    @Test
    public void hasInitedReflectsInstallAndDestroy() {
        assertFalse(ZoneService.instance.hasInited());
        install(source(zone(7, 70)));
        assertTrue(ZoneService.instance.hasInited());
        ZoneService.instance.destroy();
        assertFalse(ZoneService.instance.hasInited());
    }

    @Test
    public void destroyReturnsToUninitializedState() {
        install(source(zone(7, 70)));
        assertNotNull(ZoneService.instance.getZone(7));

        ZoneService.instance.destroy();
        ZoneService.instance.destroy(); // 幂等

        assertNull("销毁后 Silently 版返回 null", ZoneService.instance.getZoneSilently(7));
        try {
            ZoneService.instance.getZone(7);
            fail("销毁后直接版必须抛");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("尚未初始化"));
        }
    }

    @Test
    public void zoneWithoutUnitFailsTheInstall() {
        ZoneConfig orphan = zone(7, 70);
        ZoneConfigSource source = ignoreNotUsing -> Collections.singletonList(orphan);

        try {
            install(source);
            fail("区服没有挂合服单元必须在启动期失败 —— 静默跳过会让「少一个服」变成没人知道的空档");
        } catch (IllegalStateException expected) {
            assertTrue("消息要带 zoneId：" + expected.getMessage(),
                    expected.getMessage().contains("zoneId=7"));
        }
    }

    @Test
    public void loadRoundCountIsExposedForProbes() {
        assertEquals(0L, ZoneService.instance.getLoadRoundCount());
        install(source(zone(7, 70)));
        assertEquals("首次加载算第 1 轮", 1L, ZoneService.instance.getLoadRoundCount());
    }
}
