package com.zyd.game.rpc.warzone.store;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

import javax.sql.DataSource;

import org.junit.After;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

import com.zyd.game.jdbc.Jdbc;
import com.zyd.game.misc.zone.ZoneDefinition;
import com.zyd.game.misc.zone.ZoneDirectoryException;
import com.zyd.game.misc.zone.ZoneDirectorySnapshot;
import com.zyd.game.misc.zone.ZoneResourceDefinition;
import com.zyd.game.misc.zone.ZoneStatus;

/**
 * <b>真实数据库上的区服目录用例</b>：{@link JdbcZoneDirectorySource} 把资源库的
 * {@code ZoneConfig} + {@code ZoneResource} 读成 {@link ZoneDirectorySnapshot}。
 *
 * <p><b>只用测试库 {@code platform_test_zone}</b>：结构来自
 * {@code platform/db/test-fixtures/95-test-fixture-zone-directory.sql}（只含被测代码读取的列）。
 * 用例只在自己建的库里增删行，**不会**碰 `resource` 库 —— 那台库在部署环境里是真数据，
 * 一个写错的 {@code DELETE FROM ZoneConfig} 就能把全部区服定义清掉。
 *
 * <p><b>三条钉住的契约</b>：
 * <ul>
 *   <li>状态只映射成三态，且 {@code MAINTENANCE} <b>不会</b>被猜出来（资源库没有这一列）；</li>
 *   <li>目录版本是<b>内容哈希</b>：内容不变则不变（否则周期发布每轮都当成新内容），
 *       内容变了就变；区服<b>改名</b>不算内容变化；</li>
 *   <li>空目录直接抛异常 —— 空快照发布出去等于「所有服都不在任何战区」，从外部看不出是连错库。</li>
 * </ul>
 *
 * <p>缺省跳过（需要 {@code -Dplatform.db.properties}，见 {@link TestDatabases}）。
 */
public class JdbcZoneDirectorySourceTest {

    private static DataSource dataSource;

    private Jdbc jdbc;

    private JdbcZoneDirectorySource source;

    @BeforeClass
    public static void openDatabase() throws SQLException {
        TestDatabases.properties();
        TestDatabases.ensureFixtureSchema();
        dataSource = TestDatabases.fixtureSchema();
    }

    @Before
    public void createSource() {
        jdbc = new Jdbc(dataSource);
        wipe();
        source = new JdbcZoneDirectorySource(dataSource, System::currentTimeMillis);
    }

    @After
    public void cleanUp() {
        wipe();
    }

    @Test
    public void directoryShouldMapZonesResourcesAndIsolationKey() {
        insertDefaultDirectory();

        ZoneDirectorySnapshot directory = source.get();

        assertTrue("目录版本必须为正（快照构造会校验，这里顺手钉住内容哈希不为 0）",
                directory.directoryVersion() > 0);
        assertEquals("ZoneConfig 有几行就该有几个服", 5, directory.zones().size());

        List<ZoneResourceDefinition> resources = directory.resources();
        assertEquals("合服单元由 ZoneConfig.ZoneResourceId 聚合出来，空单元不会出现", 2, resources.size());
        assertEquals(100, resources.get(0).resourceId());
        assertEquals("同一单元的服要按 zoneId 升序聚在一起", List.of(1, 2, 3), resources.get(0).zoneIds());
        assertEquals(200, resources.get(1).resourceId());
        assertEquals(List.of(4, 5), resources.get(1).zoneIds());

        assertEquals("隔离域取 ZoneResource.ZoneDbName：不同区服库 = 不同隔离域",
                "zone_db_a", directory.zone(1).isolationKey());
        assertEquals("zone_db_b", directory.zone(4).isolationKey());
    }

    @Test
    public void statusShouldComeFromIsUsingAndRunWindowOnly() {
        insertDefaultDirectory();

        ZoneDirectorySnapshot directory = source.get();

        assertEquals("IsUsing=1 且没有运行窗口限制 → OPEN", ZoneStatus.OPEN, directory.zone(1).status());
        assertEquals("IsUsing=0 → CLOSED（停用）", ZoneStatus.CLOSED, directory.zone(3).status());
        assertEquals("运行起点在未来 → CLOSED（登记了但还没开服）",
                ZoneStatus.CLOSED, directory.zone(4).status());
        assertEquals("运行终点已过 → CLOSED（已关服）", ZoneStatus.CLOSED, directory.zone(5).status());
        for (ZoneDefinition zone : directory.zones()) {
            assertNotEquals("MAINTENANCE 需要运营单独标记，本类不猜（猜错的后果是维护中的服被排进战区）",
                    ZoneStatus.MAINTENANCE, zone.status());
        }
    }

    @Test
    public void versionShouldBeStableForSameContentAndChangeWhenContentChanges() {
        insertDefaultDirectory();

        long first = source.get().directoryVersion();
        long second = source.get().directoryVersion();
        assertEquals("内容没变，版本必须一样 —— 否则周期发布每轮都会得到新摘要、同一期发很多版本",
                first, second);

        jdbc.update("UPDATE ZoneConfig SET Name = ? WHERE ZoneId = ?", "改个名字", Integer.valueOf(1));
        assertEquals("改名不参与目录版本：改名不该让战区重新发布",
                first, source.get().directoryVersion());

        jdbc.update("UPDATE ZoneConfig SET IsUsing = 1 WHERE ZoneId = ?", Integer.valueOf(3));
        assertNotEquals("状态变了，版本必须变（否则内容改了却幂等命中，新内容永远发不出去）",
                first, source.get().directoryVersion());
    }

    @Test
    public void emptyZoneConfigShouldFailLoudly() {
        try {
            source.get();
            fail("空目录必须抛异常，不能返回空快照");
        } catch (ZoneDirectoryException expected) {
            assertTrue("报错要说明空目录意味着什么，实际：" + expected.getMessage(),
                    expected.getMessage().contains("ZoneConfig"));
        }
    }

    @Test
    public void zoneWithoutResourceRowShouldHaveNullIsolationKey() {
        jdbc.update("INSERT INTO ZoneConfig(ZoneId, Name, ZoneResourceId, OpenDateTime, IsUsing, "
                        + "RunStartDateTime, RunEndDateTime) "
                        + "VALUES(?, ?, ?, DATE_SUB(NOW(), INTERVAL 5 DAY), 1, NULL, NULL)",
                Integer.valueOf(7), "orphan", Integer.valueOf(300));

        ZoneDirectorySnapshot directory = source.get();

        assertNull("没有 ZoneResource 行时隔离域是 null（= 不分区），不能编一个库名出来",
                directory.zone(7).isolationKey());
        assertEquals("单元仍然存在（它由 ZoneConfig 聚合出来）", List.of(7), directory.zoneIdsOfResource(300));
    }

    private void insertDefaultDirectory() {
        jdbc.update("INSERT INTO ZoneResource(ZoneResourceId, ZoneDbName) VALUES(?, ?)",
                Integer.valueOf(100), "zone_db_a");
        jdbc.update("INSERT INTO ZoneResource(ZoneResourceId, ZoneDbName) VALUES(?, ?)",
                Integer.valueOf(200), "zone_db_b");
        insertZone(1, 100, 40, true, null, null);
        insertZone(2, 100, 10, true, null, null);
        insertZone(3, 100, 10, false, null, null);
        insertZone(4, 200, 10, true, "10 DAY", null);
        insertZone(5, 200, 10, true, null, "-10 DAY");
    }

    private void insertZone(int zoneId, int resourceId, int openDaysAgo, boolean isUsing,
                            String runStartOffset, String runEndOffset) {
        String runStart = runStartOffset == null ? "NULL"
                : "DATE_ADD(NOW(), INTERVAL " + runStartOffset + ")";
        String runEnd = runEndOffset == null ? "NULL"
                : "DATE_ADD(NOW(), INTERVAL " + runEndOffset + ")";
        jdbc.update("INSERT INTO ZoneConfig(ZoneId, Name, ZoneResourceId, OpenDateTime, IsUsing, "
                        + "RunStartDateTime, RunEndDateTime) VALUES(?, ?, ?, "
                        + "DATE_SUB(NOW(), INTERVAL " + openDaysAgo + " DAY), ?, " + runStart + ", " + runEnd + ")",
                Integer.valueOf(zoneId), "zone-" + zoneId, Integer.valueOf(resourceId),
                Integer.valueOf(isUsing ? 1 : 0));
    }

    private void wipe() {
        List<String> statements = new ArrayList<>();
        statements.add("DELETE FROM ZoneConfig");
        statements.add("DELETE FROM ZoneResource");
        for (String sql : statements) {
            try {
                jdbc.update(sql);
            } catch (RuntimeException e) {
                throw new IllegalStateException("清夹具表失败（库是不是没建？）：" + sql, e);
            }
        }
    }
}
