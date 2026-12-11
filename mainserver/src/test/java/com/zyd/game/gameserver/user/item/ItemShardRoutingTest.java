package com.zyd.game.gameserver.user.item;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

import javax.sql.DataSource;

import org.junit.Before;
import org.junit.Test;

import com.zyd.game.gameserver.db.runtime.Db;
import com.zyd.game.gameserver.db.runtime.DbGroup;
import com.zyd.game.gameserver.db.runtime.JdbcDb;
import com.zyd.game.gameserver.db.shard.DbGroupShardRouter;
import com.zyd.game.gameserver.db.shard.FunctionUserShardRouter;
import com.zyd.game.gameserver.db.shard.ShardRouter;
import com.zyd.game.gameserver.db.shard.UserShardRouter;
import com.zyd.game.jdbc.DriverManagerDataSource;
import com.zyd.game.jdbc.Jdbc;
import com.zyd.game.misc.item.ItemType;
import com.zyd.game.misc.storage.snapshot.SnapshotEntry;
import com.zyd.game.misc.storage.snapshot.SnapshotWriteException;

/**
 * <b>快照读写的分库分表真实库用例</b>：两个独立测试库 + 按用户 id 取模的路由。
 *
 * <h2>它验证什么</h2>
 * <ul>
 *   <li><b>同库同表合成一条语句</b>：同一分片内的多个用户 → 各自落到自己的库；</li>
 *   <li><b>不同库不能合成一条</b>：两个库各得一次写；</li>
 *   <li><b>读与写走同一个路由判断</b>：写进 A 库的用户，{@code load} 也必须从 A 库读到 ——
 *       这一条防的是「读 A 库、写 B 库」那类两边日志都正常的错；</li>
 *   <li><b>失败时精确报告已完成的用户</b>：让第二个分片的表不存在，
 *       {@link SnapshotWriteException#completedKeys()} 必须<b>只包含第一个分片已提交的用户</b>
 *       —— 报多了会让调用方把已写的再写一次（绝对值幂等，只是浪费），
 *       报少了才是真正的风险（调用方以为没写，实际写了）。</li>
 * </ul>
 *
 * <h2>为什么用真库而不是替身</h2>
 * 「两个库各自真的写对了」这件事只有真库能回答。建库脚本就是
 * {@code game-platform/db/schema/20-user_z.schema.sql}（唯一结构来源），用例只碰自己建的库。
 *
 * <p><b>缺省跳过</b>：没给 {@code -Dplatform.db.properties} 时跳过。
 */
public class ItemShardRoutingTest {

    private static final String DB_A = "platform_test_item_shard_a";
    private static final String DB_B = "platform_test_item_shard_b";
    private static final long USER_IN_A = 1001L;
    private static final long USER_IN_A_2 = 1003L;
    private static final long USER_IN_B = 1002L;
    private static final int DEFINE_ID = 5001;

    private Jdbc jdbcA;
    private Jdbc jdbcB;
    private DataSource sourceA;
    private DataSource sourceB;
    private ItemSnapshotSource source;

    @Before
    public void setUp() {
        Properties properties = loadProperties();
        String url = properties.getProperty("url");
        String user = properties.getProperty("user");
        String password = properties.getProperty("password");
        DataSource admin = new DriverManagerDataSource(url, user, password);

        ensureSchema(admin, DB_A);
        ensureSchema(admin, DB_B);

        sourceA = new DriverManagerDataSource(withDatabase(url, DB_A), user, password);
        sourceB = new DriverManagerDataSource(withDatabase(url, DB_B), user, password);
        jdbcA = new Jdbc(sourceA);
        jdbcB = new Jdbc(sourceB);
        jdbcA.update("DELETE FROM user_item");
        jdbcB.update("DELETE FROM user_item");

        UserShardRouter router = new FunctionUserShardRouter(
                userId -> userId % 2 == 0 ? "shardB.user_item" : "shardA.user_item",
                targetId -> {
                    if ("shardA.user_item".equals(targetId)) {
                        return jdbcA;
                    }
                    if ("shardB.user_item".equals(targetId)) {
                        return jdbcB;
                    }
                    throw new IllegalStateException("未知目标：" + targetId);
                });
        source = new ItemSnapshotSource(router);
    }

    @Test
    public void routesEachUserToItsOwnShard() {
        source.write(List.of(entry(USER_IN_A, 50L), entry(USER_IN_A_2, 70L),
                entry(USER_IN_B, 30L)));

        assertEquals("A 库应有两个用户的余额", Long.valueOf(50L), amountOf(jdbcA, USER_IN_A));
        assertEquals("A 库应有两个用户的余额", Long.valueOf(70L), amountOf(jdbcA, USER_IN_A_2));
        assertEquals("B 库应有自己的那个用户", Long.valueOf(30L), amountOf(jdbcB, USER_IN_B));
        assertEquals("B 库不应出现 A 库的用户（写错库就是这里红）", 0, countOf(jdbcB, USER_IN_A));
        assertEquals("A 库不应出现 B 库的用户", 0, countOf(jdbcA, USER_IN_B));
    }

    @Test
    public void loadUsesTheSameRouteAsWrite() {
        source.write(List.of(entry(USER_IN_B, 42L)));

        assertEquals("写进 B 库的用户必须能从 B 库读到（读 A 库会得到空状态）",
                Map.of(DEFINE_ID, 42L), source.load(USER_IN_B).amounts(ItemType.CURRENCY));
        assertTrue("A 库里不该有这个用户", source.load(USER_IN_A).amounts(ItemType.CURRENCY).isEmpty());
    }

    @Test
    public void failureOnLaterShardReportsOnlyCompletedUsers() {
        // 把 B 库的表删掉：模拟「分片库没建表 / 表名写错」。
        jdbcB.update("DROP TABLE IF EXISTS user_item");

        try {
            source.write(List.of(entry(USER_IN_A, 11L), entry(USER_IN_B, 22L)));
            fail("第二个分片写失败必须抛，而不是静默跳过 —— 静默跳过会让余额悄悄少一截");
        } catch (SnapshotWriteException expected) {
            assertEquals("已完成的用户必须精确：只有 A 库那个（B 库那条语句整条失败）",
                    Set.of(USER_IN_A), expected.completedKeys());
        }

        // 失败之后 A 库的那笔必须真的在（否则「已完成」这个说法就是假的）
        assertEquals("A 库的用户在失败前已提交", Long.valueOf(11L), amountOf(jdbcA, USER_IN_A));

        // 恢复表，避免影响其它用例/重复运行
        Properties properties = loadProperties();
        ensureSchema(new DriverManagerDataSource(properties.getProperty("url"),
                properties.getProperty("user"), properties.getProperty("password")), DB_B);
    }

    /**
     * <b>工作区库组通路</b>：{@code Db} → {@code SqlExecutor} 适配器 + 按库组分片。
     *
     * <p>这条用例存在的理由：{@code DbGroupShardRouter} 把库组算法接到
     * {@code DbSqlExecutor} 上，而它一旦「读 A 库、写 B 库」，在单库环境里永远测不出来。
     * 这里用两个 {@link JdbcDb} 冒充两个分片。
     */
    @Test
    public void dbAdapterRoutesAndReadsThroughTheSameShard() {
        Map<String, Db> dbs = new LinkedHashMap<>();
        dbs.put("shardA", new JdbcDb("shardA", sourceA));
        dbs.put("shardB", new JdbcDb("shardB", sourceB));
        DbGroup group = new ShardDbGroup(dbs);
        ShardRouter dbRouter = new DbGroupShardRouter(group, dbs::get, "user_item");
        ItemSnapshotSource dbSource = new ItemSnapshotSource(dbRouter);

        assertEquals("目标标识必须是「库别名.表名」（批量聚合的边界）",
                "shardA.user_item", dbRouter.targetOf(USER_IN_A));
        assertEquals("目标标识必须是「库别名.表名」（批量聚合的边界）",
                "shardB.user_item", dbRouter.targetOf(USER_IN_B));

        dbSource.write(List.of(entry(USER_IN_A, 50L), entry(USER_IN_A_2, 70L),
                entry(USER_IN_B, 30L)));

        // 用 Jdbc 直接读：证明真的落在各自库里，而不是「适配器自己读自己写的缓存」
        assertEquals("A 库应有两个用户的余额", Long.valueOf(50L), amountOf(jdbcA, USER_IN_A));
        assertEquals("A 库应有两个用户的余额", Long.valueOf(70L), amountOf(jdbcA, USER_IN_A_2));
        assertEquals("B 库应有自己的那个用户", Long.valueOf(30L), amountOf(jdbcB, USER_IN_B));
        assertEquals("B 库不应出现 A 库的用户", 0, countOf(jdbcB, USER_IN_A));
        assertEquals("A 库不应出现 B 库的用户", 0, countOf(jdbcA, USER_IN_B));

        // 读路径也必须经过同一个路由
        assertEquals("写进 B 库的用户必须能从 B 库读到",
                Map.of(DEFINE_ID, 30L), dbSource.load(USER_IN_B).amounts(ItemType.CURRENCY));
        assertEquals("A 库的用户必须从 A 库读到自己的余额",
                Map.of(DEFINE_ID, 50L), dbSource.load(USER_IN_A).amounts(ItemType.CURRENCY));
    }

    private static SnapshotEntry<Long, ItemSnapshot> entry(long userId, long amount) {
        return new SnapshotEntry<>(userId,
                ItemSnapshot.empty().withDelta(ItemType.CURRENCY, DEFINE_ID, amount));
    }

    private static Long amountOf(Jdbc jdbc, long userId) {
        return ItemShardTestSupport.amountOf(jdbc, userId);
    }

    private static int countOf(Jdbc jdbc, long userId) {
        return ItemShardTestSupport.countOf(jdbc, userId);
    }

    private static Properties loadProperties() {
        return ItemShardTestSupport.loadProperties();
    }

    private static String withDatabase(String url, String database) {
        return ItemShardTestSupport.withDatabase(url, database);
    }

    private static void ensureSchema(DataSource admin, String database) {
        ItemShardTestSupport.ensureSchema(admin, database);
    }

    /** 用例用的库组：偶数用户 → shardB，奇数 → shardA（与上面的路由函数同规则）。 */
    private static final class ShardDbGroup implements DbGroup {

        private final Map<String, Db> dbs;

        ShardDbGroup(Map<String, Db> dbs) {
            this.dbs = dbs;
        }

        @Override
        public String getName() {
            return "test-item-group";
        }

        @Override
        public Db getDb(long shardingId) {
            return dbs.get(shardingId % 2 == 0 ? "shardB" : "shardA");
        }

        @Override
        public Db getDb(Object shardingObject) {
            return getDb(((Number) shardingObject).longValue());
        }

        @Override
        public Db getDefaultDb() {
            return dbs.get("shardA");
        }

        @Override
        public Collection<Db> getDbs() {
            return new ArrayList<>(dbs.values());
        }

        @Override
        public Collection<Db> getDbs(String regexName) {
            List<Db> matched = new ArrayList<>();
            for (Db db : dbs.values()) {
                if (db.getName().matches(regexName)) {
                    matched.add(db);
                }
            }
            return matched;
        }
    }
}
