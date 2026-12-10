package com.zyd.game.gameserver.zone.config;

import com.zyd.game.gameserver.zone.Zone;
import com.zyd.game.gameserver.zone.ZoneManager;
import com.zyd.game.gameserver.zone.ZoneResource;
import org.junit.After;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

import static org.junit.Assert.*;

/**
 * 「改配置 → 区服重建」这条热更路径，在<b>真实数据库</b>上端到端跑一遍。
 *
 * <h2>为什么需要它</h2>
 * 已有的覆盖是断开的：{@code ZoneRuntimeCoordinatorTest} 用假配置源证明「差异算得对」，
 * {@code ZoneLoaderTest} 证明「行能映射成配置」，但<b>没有一条用例把两者串起来</b>。
 * 真实进程那边（{@code platform-results/2026-11-13_zone-startup-summary/}）只验证了「配置没变 → 不重建」，
 * 因为那里连的是部署方的库、不能改数据。于是「改了一行之后到底会不会重建」在端到端层面是空白。
 *
 * <h2>它钉住的五条</h2>
 * <ol>
 *   <li><b>一行都不改 → 所有实例保留</b>。真实库的往返（读两遍、算两遍差异）不能把实例换掉；</li>
 *   <li><b>改热可变字段（在线上限）→ 实例保留，新值立刻可读</b>（2026-12-01 热更分级：
 *       只有结构字段才重建，其余零踢人）；</li>
 *   <li><b>改结构字段（{@code ZoneResource.ZoneDbName}）→ 单元与其下区服重建</b> —— 否则会串库；</li>
 *   <li><b>删一行 → 只销毁那个服</b>，同单元兄弟服保留同一实例
 *       （{@code zoneIdList} 不再参与结构比较）；</li>
 *   <li><b>删一行 → 只影响它所在的单元</b>：另一个单元的区服必须原样保留。</li>
 * </ol>
 *
 * <p><b>第 1 条不负责守「库时间不能进结构比较」</b>：MySQL 的 {@code NOW()} 只到秒，
 * 连续两轮加载通常落在同一秒里，比了也看不出差异。那条口径由纯逻辑用例
 * {@code ZoneConfigTest} 直接构造两个不同 {@code nowDateTime} 来守（2026-11-16 实测：
 * 给它注入「比较 nowDateTime」会红，而本用例<b>不会</b> —— 所以别把这条留在这里守）。
 *
 * <h2>缺省跳过</h2>
 * 与 {@link ZoneLoaderTest} 共用 {@link ZoneFixtureDatabase}（测试库 {@code platform_test_zone_runtime}），
 * 需要 {@code -Dplatform.db.properties=<仓库外文件>}。**不碰部署方的 {@code resource} 库**。
 */
public class ZoneHotReloadWithRealDatabaseTest {

    private ZoneManager manager;

    @BeforeClass
    public static void openDatabase() {
        ZoneFixtureDatabase.open();
    }

    @Before
    public void cleanTables() {
        ZoneFixtureDatabase.clean();
    }

    /**
     * 每个用例一个管理者，用完必须 {@code destroy()}。
     *
     * <p>不销毁的后果不是报错，而是下一个用例看到上一轮的残留对象 —— 断言会随执行顺序变化，
     * 那种失败最难查（同一份代码有时绿有时红）。
     */
    @After
    public void destroyManager() {
        if (manager != null) {
            manager.destroy();
            manager = null;
        }
    }

    @Test
    public void unchangedRoundKeepsEveryInstance() {
        twoZones();
        init();
        Zone zone7 = zone(7);
        Zone zone8 = zone(8);
        assertEquals("首次加载算第 1 轮", 1L, manager.getLoadRoundCount());

        manager.loadZoneList();

        assertSame("配置没变就必须保留同一实例：真实库往返两遍不能把运行期对象换掉"
                + "（「库时间不能进 isConsistent」由 ZoneConfigTest 守，不在这里 —— NOW() 只到秒）",
                zone7, manager.getZone(7));
        assertSame(zone8, manager.getZone(8));
        assertEquals("轮数要涨（否则「热更在跑」这件事无法观测）", 2L, manager.getLoadRoundCount());
    }

    @Test
    public void changedMaxOnlineKeepsTheInstanceAndAppliesImmediately() {
        twoZones();
        init();
        Zone zone7 = zone(7);
        Zone zone8 = zone(8);
        assertEquals("前置：库里的初始值", 5000, zone7.getZoneConfig().getMaxOnlineCount());

        ZoneFixtureDatabase.jdbc().update("UPDATE ZoneConfig SET MaxOnlineCount = 9000 WHERE ZoneId = 7");
        manager.loadZoneList();

        assertSame("在线上限是热可变字段：只换配置引用，不重建（重建会踢光在线玩家）",
                zone7, manager.getZone(7));
        assertEquals("新值要立刻可读", 9000, zone7.getZoneConfig().getMaxOnlineCount());
        assertSame("其余服同样保留", zone8, manager.getZone(8));
        assertEquals(2L, manager.getLoadRoundCount());
    }

    /**
     * 改结构字段（{@code ZoneResource.ZoneDbName}）→ 单元与其下区服重建。
     *
     * <p>这是与上一条成对的判据：热字段不重建、结构字段必须重建。少了这一条，
     * 「不重建」可以被实现成「永远不重建」而不被发现（那样会串库）。
     */
    @Test
    public void changedZoneDbNameRebuildsTheUnit() {
        twoZones();
        init();
        Zone zone7 = zone(7);
        ZoneResource unit70 = manager.getZoneResource(70);

        ZoneFixtureDatabase.jdbc().update(
                "UPDATE ZoneResource SET ZoneDbName = 'zone_db_70b' WHERE ZoneResourceId = 70");
        manager.loadZoneList();

        assertNotSame("区服库名变了 = 换了数据落点，单元必须重建", unit70, manager.getZoneResource(70));
        assertNotSame("单元重建时其下区服也必须重建（否则它们还指着旧单元）", zone7, manager.getZone(7));
        assertEquals(2L, manager.getLoadRoundCount());
    }

    /**
     * 删掉一个服：它消失，<b>同单元的兄弟服保留同一实例</b>。
     *
     * <p>2026-12-01 热更分级后，单元的 {@code zoneIdList} 不再参与结构比较 ——
     * 区服增删由逐服差异处理，不该把同单元其它服一起踢下线（早先是那样的，见 {@code migration-behaviour.md} §2.7）。
     */
    @Test
    public void removedRowDestroysOnlyThatZone() {
        twoZones();
        init();
        Zone zone7 = zone(7);
        zone(8);

        ZoneFixtureDatabase.jdbc().update("DELETE FROM ZoneConfig WHERE ZoneId = 8");
        manager.loadZoneList();

        assertNull("配置里删掉的服必须从索引消失（否则玩家会被路由到已下线的服）",
                manager.getZone(8));
        assertNull("按名字也查不到", manager.getZone("s8"));
        assertSame("同单元的兄弟服保留同一实例：删一个服不该重启整个单元",
                zone7, manager.getZone(7));
        assertEquals("单元里只剩一个服",
                java.util.Collections.singletonList(7),
                manager.getZoneResource(70).getZoneIdList());
        assertEquals(2L, manager.getLoadRoundCount());
    }

    /**
     * 删掉一个服：<b>只影响它所在的单元</b>。另一个单元的区服必须原样保留。
     *
     * <p>这条与上一条是一对：上一条说明「影响面是单元」，这条证明「影响面<b>不超过</b>单元」。
     * 只有上一条时，很容易把它读成「删一个服重启全服」。
     */
    @Test
    public void removedRowInItsOwnUnitLeavesTheOtherUnitAlone() {
        ZoneFixtureDatabase.insertResource(70, "zone_db_70", "cache_redis1");
        ZoneFixtureDatabase.insertResource(80, "zone_db_80", "cache_redis1");
        ZoneFixtureDatabase.insertZone(7, "s7", 70, true);
        ZoneFixtureDatabase.insertZone(8, "s8", 80, true);
        init();
        Zone zone7 = zone(7);
        zone(8);

        ZoneFixtureDatabase.jdbc().update("DELETE FROM ZoneConfig WHERE ZoneId = 8");
        manager.loadZoneList();

        assertNull(manager.getZone(8));
        assertNull("单元 80 下面一个服都不剩，单元本身也该消失",
                manager.getZoneResource(80));
        assertSame("另一个单元的区服必须保留同一实例", zone7, manager.getZone(7));
        assertEquals(2L, manager.getLoadRoundCount());
    }

    private void twoZones() {
        ZoneFixtureDatabase.insertResource(70, "zone_db_70", "cache_redis1");
        ZoneFixtureDatabase.insertZone(7, "s7", 70, true);
        ZoneFixtureDatabase.insertZone(8, "s8", 70, true);
    }

    private void init() {
        manager = ZoneManager.forTest(new ZoneLoader(ZoneFixtureDatabase.db(), ZoneFixtureDatabase.db()));
    }

    private Zone zone(int zoneId) {
        Zone zone = manager.getZone(zoneId);
        if (zone == null) {
            throw new IllegalStateException("<ZoneHotReloadWithRealDatabaseTest> 首次加载没建出区服 "
                    + zoneId + "，当前=" + manager.getZoneIdList());
        }
        return zone;
    }
}
