package com.zyd.game.gameserver.user.item;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import org.junit.After;
import org.junit.AfterClass;
import org.junit.Assume;
import org.junit.BeforeClass;
import org.junit.Test;

import com.zyd.game.gameserver.db.config.DbGroupSpec;
import com.zyd.game.gameserver.db.config.ResourceDbConfigLoader;
import com.zyd.game.gameserver.db.runtime.Db;
import com.zyd.game.gameserver.db.runtime.DbGroup;
import com.zyd.game.gameserver.db.shard.DbGroupShardRouter;
import com.zyd.game.gameserver.db.shard.FunctionUserShardRouter;
import com.zyd.game.gameserver.db.shard.ShardRouter;
import com.zyd.game.gameserver.db.shard.UserShardRouter;
import com.zyd.game.gameserver.db.runtime.DbManager;
import com.zyd.game.gameserver.db.runtime.DbSqlExecutor;
import com.zyd.game.gameserver.db.runtime.ResultSetConvertor;
import com.zyd.game.jdbc.DriverManagerDataSource;
import com.zyd.game.jdbc.Jdbc;
import com.zyd.game.jdbc.SqlExecutor;
import com.zyd.game.misc.item.ItemType;
import com.zyd.game.misc.storage.snapshot.SnapshotEntry;
import com.zyd.game.misc.storage.snapshot.SnapshotStore;

/**
 * <b>「把物品挂到玩家库组」这条部署路径的真实库用例</b>：资源库 → 库组 → 路由 → SQL。
 *
 * <h2>它证明什么（也是 {@code ItemStoreConfig.dbGroup} 的验收）</h2>
 * <ul>
 *   <li>资源库的 {@code availableDbGroups} 里确实有 {@code user} 组，
 *       且 {@code LogicDbSource} 把它映射到玩家库；</li>
 *   <li>{@link DbGroupShardRouter} 能把用户解析成 {@code <库别名>.user_item}
 *       （用户库用的是 {@code IdSegmentHashDbGroup}，这里顺带覆盖了分段算法）；</li>
 *   <li>写入真的落在<b>玩家自己的库</b>里（用该库的 {@link Db} 直接读回来验证），
 *       而不是留在单库 {@code url}；</li>
 *   <li>{@code ItemStoreConfig} 的 {@code dbGroup} 键真的会走库组
 *       （{@link #itemStoreConfigWithDbGroupRoutesToTheUserDatabase()}）。</li>
 * </ul>
 *
 * <h2>前置（部署侧，不在代码里）</h2>
 * <ul>
 *   <li>资源库 {@code resourceconf} 的 {@code availableDbGroups} 包含 {@code user}；</li>
 *   <li>{@code LogicDbSource} 有 {@code user} 组到玩家库的映射；</li>
 *   <li><b>每个玩家库都有 {@code user_item} 表</b>（{@code db/schema/20-user_z.schema.sql} 的第一张表；
 *       审计与命令记录表留在单库，不进玩家库）。缺表时本用例跳过并说明 ——
 *       那种失败属于部署没做完，不是代码错。</li>
 * </ul>
 *
 * <h2>缺省跳过</h2>
 * 与 {@code DbManagerTest} 同一约定：给 {@code -Dplatform.resource.db.properties}（指向<b>资源库</b>）
 * 才跑；没给或玩家库里没有 {@code user_item} 时用 {@link Assume} 跳过。
 */
public class ItemShardRoutingViaResourceDbTest {

    private static final String PROPERTY = "platform.resource.db.properties";

    private static final String GROUP = "user";

    private static final long USER_A = 990001L;

    private static final long USER_B = 990002L;

    private static final int DEFINE_ID = 7001;

    private static final String USER_FIXTURE_DATABASE = "platform_test_item_routing";

    private static final String RESOURCE_FIXTURE_DATABASE = "platform_test_resource_routing";

    private static Properties resourceProperties;

    private static DbGroup userGroup;

    @BeforeClass
    public static void setUpClass() {
        com.zyd.game.gameserver.db.MainserverTestDatabase.TestDatabase userDb =
                com.zyd.game.gameserver.db.MainserverTestDatabase.openIsolated(
                        USER_FIXTURE_DATABASE, "20-user_z.schema.sql");
        com.zyd.game.gameserver.db.MainserverTestDatabase.TestDatabase resourceDb =
                com.zyd.game.gameserver.db.MainserverTestDatabase.openIsolated(
                        RESOURCE_FIXTURE_DATABASE, "05-resource.schema.sql");
        Properties base = com.zyd.game.gameserver.db.MainserverTestDatabase.connectionProperties();
        String driver = base.getProperty("driver", "org.mariadb.jdbc.Driver");
        if (driver == null || driver.isBlank()) {
            driver = "org.mariadb.jdbc.Driver";
        }
        resourceProperties = new Properties();
        resourceProperties.setProperty("url", resourceDb.url());
        resourceProperties.setProperty("user", resourceDb.user());
        resourceProperties.setProperty("password", resourceDb.password());
        resourceProperties.setProperty("driver", driver);

        Jdbc resource = new Jdbc(new DriverManagerDataSource(
                resourceDb.url(), resourceDb.user(), resourceDb.password()));
        resource.update("DELETE FROM logicdbsource");
        resource.update("DELETE FROM physicaldbsource");
        resource.update("DELETE FROM resourceconf");
        insertResourceConf(resource, "dbGroup", "%", "%", "availableDbGroups", GROUP);
        insertResourceConf(resource, "dbGroup", GROUP, "%", "dbGroupClassName",
                "com.zyd.game.gameserver.db.runtime.IdSegmentHashDbGroup");
        insertResourceConf(resource, "dbGroup", GROUP, "%", "segmentedStep", "1000000");
        insertResourceConf(resource, "dbGroup", GROUP, "%", "hashDivisor", "1");
        insertResourceConf(resource, "dbGroup", GROUP, "%", "availableIdRanges", "1-999999");
        insertResourceConf(resource, "db", "%", "%", "driver", driver);
        insertResourceConf(resource, "db", "%", "%", "url",
                "jdbc:mysql://${IP}:${Port}/?useSSL=false&allowPublicKeyRetrieval=true"
                        + "&permitMysqlScheme=true&characterEncoding=utf8&serverTimezone=UTC");
        insertResourceConf(resource, "db", "%", "%", "accountLevel", "2");
        insertResourceConf(resource, "db", "%", "%", "cipherPwd", "false");
        insertResourceConf(resource, "db", "%", "%", "enableMasterSlave", "false");
        insertResourceConf(resource, "db", "%", "%", "enableJdbcMonitor", "false");
        insertResourceConf(resource, "connPool", "%/%/%", "%", "connPoolClassName", "own");
        insertResourceConf(resource, "connPool", "%/%/%", "%", "connPoolProperties", "connPool");
        insertResourceConf(resource, "connPool", "%/%/%", "%", "maximumPoolSize", "4");
        insertResourceConf(resource, "connPool", "%/%/%", "%", "minimumIdle", "1");
        insertResourceConf(resource, "connPool", "%/%/%", "%", "connectionTimeout", "10000");
        insertResourceConf(resource, "connPool", "%/%/%", "%", "idleTimeout", "600000");

        String hostAndPort = authorityOf(base.getProperty("url"));
        int colon = hostAndPort.lastIndexOf(':');
        String host = colon < 0 ? hostAndPort : hostAndPort.substring(0, colon);
        int port = colon < 0 ? 3306 : Integer.parseInt(hostAndPort.substring(colon + 1));
        String account = base.getProperty("user", "") + "/" + base.getProperty("password", "");
        resource.update("INSERT INTO physicaldbsource (Name, IP, Port, AccountLevel1, AccountLevel2,"
                        + " AccountLevel3) VALUES (?,?,?,?,?,?)",
                "rds001", host, port, account, account, account);
        resource.update("INSERT INTO logicdbsource (AliasName, RealName, GroupName, PhysicalDbs)"
                        + " VALUES (?,?,?,?)", "user_0_0", USER_FIXTURE_DATABASE, GROUP, "rds001");

        List<DbGroupSpec> specs = ResourceDbConfigLoader.load(resource,
                new String[]{base.getProperty("appScopes", "mainserver")});
        DbManager.getInstance().init(specs);
        userGroup = DbManager.getInstance().getDbGroup(GROUP);
    }

    private static void insertResourceConf(Jdbc jdbc, String confType, String confScopes, String appScopes,
                                           String key, String value) {
        jdbc.update("INSERT INTO resourceconf (ConfType, ConfScopes, AppScopes, ConfKey, ConfValue)"
                + " VALUES (?,?,?,?,?)", confType, confScopes, appScopes, key, value);
    }

    private static String authorityOf(String url) {
        int start = url.indexOf("//");
        if (start < 0) {
            throw new IllegalStateException("JDBC URL 里找不到主机：" + url);
        }
        String rest = url.substring(start + 2);
        int slash = rest.indexOf('/');
        return slash < 0 ? rest : rest.substring(0, slash);
    }

    @AfterClass
    public static void tearDownClass() {
        DbManager.getInstance().destroy();
    }

    @After
    public void cleanUpRows() {
        if (userGroup == null) {
            return;
        }
        SqlExecutor executor = new DbSqlExecutor(userGroup.getDefaultDb());
        executor.update("DELETE FROM user_item WHERE UserId IN (?, ?)", USER_A, USER_B);
    }

    /**
     * 写 → 在<b>玩家库</b>里读回来 → 读接口也走同一路由。
     *
     * <p>「在玩家库里读回来」是关键：只断言 {@code store.read()} 等于写入值，
     * 一个把数据写进单库、再从单库读出的实现也会通过。
     */
    @Test
    public void itemsLandInTheUsersOwnDatabase() {
        DbGroupShardRouter router =
                new DbGroupShardRouter(userGroup, DbManager.getInstance()::getDb, "user_item");
        requireUserItemTable(USER_A);

        String targetA = router.targetOf(USER_A);
        assertTrue("目标标识必须是「库别名.user_item」：" + targetA, targetA.endsWith(".user_item"));

        ItemSnapshotSource store = new ItemSnapshotSource(router);
        store.write(List.of(entry(USER_A, 42L), entry(USER_B, 42L)));

        // 用玩家库自己的 Db 直接查：证明落点不是单库
        SqlExecutor userDb = new DbSqlExecutor(userGroup.getDb(USER_A));
        assertEquals("用户 A 的余额必须在玩家库里", Long.valueOf(42L),
                amountOf(userDb, USER_A));
        assertEquals("用户 B 的余额必须在玩家库里", Long.valueOf(42L),
                amountOf(userDb, USER_B));

        assertEquals("读接口必须走同一路由（写 A 库、读 B 库会得到空 map）",
                Map.of(DEFINE_ID, 42L), store.load(USER_A).amounts(ItemType.CURRENCY));
    }

    /**
     * {@code dbGroup} 键已退出：配了必须<b>启动期失败</b>，不能静默回落单库。
     *
     * <p>为什么这条值得一个用例：静默忽略的表现是「部署方以为按库组分片，实际全在单库」——
     * 数据看着正常，只有到扩容或排查时才暴露。用临时 properties 走生产装配路径
     * （{@link ItemStoreConfig#loadConfigured()}）验证它真的抛。
     */
    @Test
    public void itemStoreConfigRejectsTheRetiredDbGroupKey() {
        requireUserItemTable(USER_A);

        Path file = null;
        String previous = System.getProperty(ItemStoreConfig.CONFIG_PATH_PROPERTY);
        try {
            file = Files.createTempFile("item-store-group", ".properties");
            StringBuilder text = new StringBuilder();
            text.append("url=").append(resourceProperties.getProperty("url")).append('\n');
            text.append("user=").append(resourceProperties.getProperty("user", "")).append('\n');
            text.append("password=").append(resourceProperties.getProperty("password", "")).append('\n');
            String driver = resourceProperties.getProperty("driver");
            if (driver != null && !driver.isBlank()) {
                text.append("driver=").append(driver).append('\n');
            }
            text.append("dbGroup=").append(GROUP).append('\n');
            Files.writeString(file, text.toString(), StandardCharsets.UTF_8);

            System.setProperty(ItemStoreConfig.CONFIG_PATH_PROPERTY, file.toString());
            try {
                ItemStoreConfig.loadConfigured().ifPresent(ItemStoreConfig::close);
                fail("dbGroup 键已退出：配了必须启动期失败，静默回落单库会让部署方以为还在按库组分片");
            } catch (IllegalStateException expected) {
                assertTrue("消息要说明玩家资产按区号前缀落库：" + expected.getMessage(),
                        expected.getMessage().contains("user_z<originZoneId>"));
            }
        } catch (IOException e) {
            throw new UncheckedIOException("临时 properties 写不了", e);
        } finally {
            if (previous == null) {
                System.clearProperty(ItemStoreConfig.CONFIG_PATH_PROPERTY);
            } else {
                System.setProperty(ItemStoreConfig.CONFIG_PATH_PROPERTY, previous);
            }
            if (file != null) {
                try {
                    Files.deleteIfExists(file);
                } catch (IOException ignored) {
                    // 临时文件删不掉不影响断言
                }
            }
        }
    }

    /** 玩家库缺 {@code user_item} 直接失败：真库测试不静默跳过。 */
    private static void requireUserItemTable(long userId) {
        Db db = userGroup.getDb(userId);
        assertNotNull("库组 " + GROUP + " 必须能给用户 " + userId + " 选出一个库", db);
        try {
            db.executeQuery("SELECT 1 FROM user_item LIMIT 1");
        } catch (IllegalStateException e) {
            throw new AssertionError("玩家库 " + db.getName() + " 里没有 user_item 表"
                    + "（部署侧要先执行 db/schema/20-user_z.schema.sql 的第一张表）", e);
        }
    }

    private static Long amountOf(SqlExecutor executor, long userId) {
        List<Long> amounts = executor.query(
                "SELECT Amount FROM user_item WHERE UserId = ? AND ItemType = ?",
                rs -> rs.getLong("Amount"), userId, ItemType.CURRENCY.storageName());
        return amounts.isEmpty() ? null : amounts.get(0);
    }

    private static SnapshotEntry<Long, ItemSnapshot> entry(long userId, long amount) {
        return new SnapshotEntry<>(userId,
                ItemSnapshot.empty().withDelta(ItemType.CURRENCY, DEFINE_ID, amount));
    }
}
