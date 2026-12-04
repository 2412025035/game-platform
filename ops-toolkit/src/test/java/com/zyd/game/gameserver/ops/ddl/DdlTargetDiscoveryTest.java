package com.zyd.game.gameserver.ops.ddl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.Test;

import com.zyd.game.gameserver.db.config.ConnPoolSpec;
import com.zyd.game.gameserver.db.config.DbGroupSpec;
import com.zyd.game.gameserver.db.config.DbSpec;

/**
 * {@link DdlTargetDiscovery} 的实例去重、按范围过滤与主从拒绝。
 *
 * <h2>为什么「按实例去重」要钉</h2>
 * 基线里 14 个逻辑库全部指向同一个物理实例。若不去重，那个实例会被扫描 14 次
 * （每次一条 {@code SHOW DATABASES}），报告里也会把同一批库列 14 遍。
 *
 * <h2>为什么「主从多池」要拒绝</h2>
 * DDL 写主库还是从库没有唯一答案。猜一个会把只读实例改坏（随后复制冲突），
 * 而那种损坏在报告里显示为「成功」。
 *
 * <h2>敏感性（1:1）</h2>
 * 去掉 {@code scope.matches(...)} 过滤 → {@link #filtersDatabasesByScope()} 红。
 */
public class DdlTargetDiscoveryTest {

    private static DbSpec db(String alias, String url, String user) {
        ConnPoolSpec pool = new ConnPoolSpec("pool", "", url, user, "pwd", Map.of());
        return new DbSpec(alias, alias, "user", false, false, false, List.of(pool));
    }

    private static DbGroupSpec group(String name, DbSpec... dbs) {
        return new DbGroupSpec("SingleDbGroup", name, Map.of(), Arrays.asList(dbs));
    }

    private static DdlTargetDiscovery discovery(List<DbGroupSpec> groups, Map<String, List<String>> databasesByHost) {
        DdlDatabaseScanner scanner = instance -> {
            List<String> databases = databasesByHost.get(instance.displayName());
            return databases == null ? Collections.<String>emptyList() : databases;
        };
        return new DdlTargetDiscovery(() -> groups, scanner);
    }

    @Test
    public void groupsInstancesAndScansEachOnce() throws SQLException {
        List<DbGroupSpec> groups = List.of(
                group("user", db("user_0_0", "jdbc:mysql://db1:3306/", "ddl"),
                        db("user_z7", "jdbc:mysql://db1:3306/", "ddl")),
                group("zone", db("zone_u70", "jdbc:mysql://db2:3306/", "ddl")));
        Map<String, List<String>> found = new LinkedHashMap<String, List<String>>();
        found.put("db1:3306", List.of("user_z7", "user_z8"));
        found.put("db2:3306", List.of("zone_u70"));

        DdlPlan plan = discovery(groups, found).discover(DdlScope.ALL);

        assertEquals("两个实例（同一实例被两个逻辑库引用只算一次）", 2, plan.instanceCount());
        assertEquals("库名来自实例扫描结果，不是逻辑库别名",
                List.of("user_z7", "user_z8"), plan.databasesOf(plan.instances().get(0)));
        assertEquals(List.of("zone_u70"), plan.databasesOf(plan.instances().get(1)));
    }

    @Test
    public void filtersDatabasesByScope() throws SQLException {
        List<DbGroupSpec> groups = List.of(group("user", db("user_0_0", "jdbc:mysql://db1:3306/", "ddl")));
        Map<String, List<String>> found = Map.of("db1:3306",
                List.of("user_z7", "zone_u70", "user", "mysql", "user_z7_backup"));

        DdlPlan userPlan = discovery(groups, found).discover(DdlScope.USER);
        DdlPlan zonePlan = discovery(groups, found).discover(DdlScope.ZONE);

        assertEquals("只留 user_z*，备份库与单库模式都排除",
                List.of("user_z7"), userPlan.databasesOf(userPlan.instances().get(0)));
        assertEquals(List.of("zone_u70"), zonePlan.databasesOf(zonePlan.instances().get(0)));
    }

    @Test
    public void instanceWithoutMatchingDatabasesIsNotInThePlan() throws SQLException {
        List<DbGroupSpec> groups = List.of(
                group("user", db("user_0_0", "jdbc:mysql://db1:3306/", "ddl")),
                group("zone", db("zone_0", "jdbc:mysql://db2:3306/", "ddl")));
        Map<String, List<String>> found = Map.of(
                "db1:3306", List.of("user_z7"),
                "db2:3306", List.of("zone"));

        DdlPlan plan = discovery(groups, found).discover(DdlScope.USER);

        assertEquals("db2 上没有匹配的库 → 不进计划（否则报告会列一个空实例）", 1, plan.instanceCount());
    }

    @Test
    public void emptyGroupsProduceEmptyPlan() throws SQLException {
        assertTrue(discovery(List.of(), Map.of()).discover(DdlScope.ALL).isEmpty());
    }

    @Test
    public void masterSlavePoolsAreRejected() {
        ConnPoolSpec master = new ConnPoolSpec("pool", "", "jdbc:mysql://db1:3306/", "ddl", "pwd", Map.of());
        ConnPoolSpec slave = new ConnPoolSpec("pool", "", "jdbc:mysql://db1-slave:3306/", "ddl", "pwd", Map.of());
        DbSpec withTwoPools = new DbSpec("user_z7", "user_z7", "user", false, true, false,
                List.of(master, slave));
        List<DbGroupSpec> groups = List.of(group("user", withTwoPools));

        try {
            discovery(groups, Map.of()).discover(DdlScope.USER);
            fail("主从两个连接池：DDL 写哪一边没有唯一答案，必须拒绝");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("user_z7"));
            assertTrue(expected.getMessage().contains("2 个连接池"));
        } catch (SQLException e) {
            fail("不该走到扫描阶段：" + e);
        }
    }

    @Test
    public void scanFailureIsPropagatedWithInstanceContext() {
        List<DbGroupSpec> groups = List.of(group("user", db("user_0_0", "jdbc:mysql://db1:3306/", "ddl")));
        DdlDatabaseScanner failing = instance -> {
            throw new SQLException("Access denied for user 'ddl'");
        };
        DdlTargetDiscovery discovery = new DdlTargetDiscovery(() -> groups, failing);

        try {
            discovery.discover(DdlScope.USER);
            fail("扫描失败必须抛（跳过会让「它的库没建表」变成静默空档）");
        } catch (SQLException expected) {
            assertTrue(expected.getMessage().contains("Access denied"));
        }
    }

    @Test
    public void dbWithoutPoolsIsSkipped() throws SQLException {
        DbSpec noPool = new DbSpec("user_z7", "user_z7", "user", false, false, false, new ArrayList<ConnPoolSpec>());
        List<DbGroupSpec> groups = List.of(group("user", noPool));

        assertTrue("没有连接池的库连不上，不能进计划",
                discovery(groups, Map.of("db1:3306", List.of("user_z7"))).discover(DdlScope.USER).isEmpty());
    }

    @Test
    public void singleScopeUsesGivenInstanceAndFixedDatabase() {
        DdlInstance instance = new DdlInstance("jdbc:mysql://db1:3306/", "ddl", "pwd");

        DdlPlan plan = DdlTargetDiscovery.single(instance, DdlScope.CONFIG);

        assertEquals("单库不扫实例，计划里只有给的这一个", 1, plan.instanceCount());
        assertEquals(List.of("platform_config"), plan.databasesOf(instance));
    }

    @Test
    public void singleRejectsShardedScope() {
        DdlInstance instance = new DdlInstance("jdbc:mysql://db1:3306/", "ddl", "pwd");
        try {
            DdlTargetDiscovery.single(instance, DdlScope.USER);
            fail("分片范围要先扫实例，不能按单库处理");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("user"));
        }
    }

    @Test
    public void discoverRejectsSingleDatabaseScope() {
        try {
            discovery(List.of(), Map.of()).discover(DdlScope.CONFIG);
            fail("单库范围不该扫实例：空扫描会被误读成「没有匹配的库」");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("config"));
        } catch (SQLException e) {
            fail("不该走到扫描阶段：" + e);
        }
    }
}
