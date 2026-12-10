package com.zyd.game.gameserver.db.runtime;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Properties;

import org.junit.AfterClass;
import org.junit.Assume;
import org.junit.BeforeClass;
import org.junit.Test;

import com.zyd.game.gameserver.db.config.DbGroupSpec;
import com.zyd.game.gameserver.db.config.ResourceDbConfigLoader;
import com.zyd.game.jdbc.DriverManagerDataSource;
import com.zyd.game.jdbc.Jdbc;

/**
 * {@link DbManager} 的<b>真实资源库 + 真实业务库</b>用例：从配置树建池，再在选出来的库上发一条 SQL。
 *
 * <h2>它证明什么</h2>
 * 把「配置树 → 建池 → 选库 → 发 SQL」这条完整链路跑通：库名（{@code catalog}）有没有下发、
 * 连接池参数能不能被 Hikari 接受、选库算法与池是不是指向同一个库。
 *
 * <h2>缺省跳过</h2>
 * {@code -Dplatform.resource.db.properties}（指向<b>资源库</b>），与
 * {@code ResourceDbConfigLoaderTest} / {@code DbSelectorParityTest} 同一约定。
 *
 * <h2>敏感性（1:1）</h2>
 * 把 {@code DbManager.createDb} 传给 {@link JdbcDb} 的 {@code db.realName()} 换成 {@code null}
 * （等价于「不下发 catalog」）→ {@link #defaultDbIsSelected} 红（{@code SELECT DATABASE()} 返回 null），
 * 实测 {@code expected:<resource> but was:<null>}。
 * 注意 {@link #defaultDbCanQuery} 抓不到这个缺陷：{@code SELECT 1} 不需要任何库。
 *
 * <p>把 {@code DbManager.createDb} 里的池去重改回「每个逻辑库建一个池」→
 * {@link #identicalPoolSpecsShareOnePool} 红（实测 {@code expected:<1> but was:<14>}）。
 */
public class DbManagerTest {

    private static final String PROPERTY = "platform.resource.db.properties";

    @BeforeClass
    public static void setUp() {
        String path = System.getProperty(PROPERTY);
        Assume.assumeTrue("未提供 -D" + PROPERTY + "，跳过真实库用例", path != null && !path.isBlank());
        Assume.assumeTrue("properties 文件不存在：" + path, Files.isRegularFile(Path.of(path)));
        Properties props = new Properties();
        try (InputStream in = Files.newInputStream(Path.of(path))) {
            props.load(in);
        } catch (Exception e) {
            throw new IllegalStateException("读取 " + path + " 失败", e);
        }
        String url = props.getProperty("url");
        if (url.startsWith("jdbc:mysql:") && !url.contains("permitMysqlScheme")) {
            url = url + (url.contains("?") ? "&" : "?") + "permitMysqlScheme=true";
        }
        String appScopes = props.getProperty("appScopes", "mainserver");
        List<DbGroupSpec> specs = ResourceDbConfigLoader.load(
                new Jdbc(new DriverManagerDataSource(url, props.getProperty("user"), props.getProperty("password"))),
                appScopes.split("/"));
        DbManager.getInstance().init(specs);
        // 懒建池：init 只登记元数据。放在这里断言，是因为各 @Test 会按需把池建起来，
        // 到那时再断言「池数为 0」就只能证明方法顺序，证明不了懒建。
        assertEquals("init 阶段不应建任何连接池", 0, DbManager.getInstance().getPoolCount());
        assertEquals(0, DbManager.getInstance().getPoolCreateCount());
    }

    @AfterClass
    public static void tearDown() {
        DbManager.getInstance().destroy();
    }

    @Test
    public void groupsAndDbsAreRegistered() {
        List<String> groups = DbManager.getInstance().getDbGroupNameList();
        assertFalse("至少应登记一组库", groups.isEmpty());
        assertTrue("基线里应有 resource 组：" + groups, groups.contains("resource"));
        assertTrue("基线里应有 user 组：" + groups, groups.contains("user"));
        assertFalse("库别名不应为空", DbManager.getInstance().getDbNameList().isEmpty());
    }

    @Test
    public void defaultDbCanQuery() {
        DbGroup group = DbManager.getInstance().getDbGroup("resource");
        Db db = group.getDefaultDb();
        assertNotNull("resource 组的默认库不能为 null", db);
        assertEquals("池子能连上并跑通一条 SQL", 1, db.executeQuery("SELECT 1"));
    }

    /**
     * 库里真的有「当前库」吗 —— 用 {@code SELECT DATABASE()} 判定，而不是 {@code SELECT 1}。
     *
     * <p><b>为什么不用 {@code SELECT 1}</b>：{@code SELECT 1} 不需要任何库，连上服务器就能返回一行，
     * 所以「没下发 catalog」时它照样通过 —— 实测（2026-11-18）把 {@code DbManager.createDb} 的
     * {@code catalog} 去掉，{@link #defaultDbCanQuery} 仍是绿的，只有这条会红。
     */
    @Test
    public void defaultDbIsSelected() {
        Db db = DbManager.getInstance().getDbGroup("resource").getDefaultDb();
        assertNotNull("resource 组的默认库不能为 null", db);
        String current = db.executeQueryObject("SELECT DATABASE()", new ResultSetConvertor<String>() {
            @Override
            public String convert(java.sql.ResultSet rs) throws java.sql.SQLException {
                return rs.getString(1);
            }
        });
        assertEquals("基线 URL 不带库名，库名只能靠 catalog 下发", db.getName(), current);
    }

    /**
     * 14 个逻辑库指向同一个物理库、同一份池参数 → 必须只有 1 个物理连接池。
     *
     * <p>这不是省资源的小优化：外部实现按 {@code ConnPoolInfo} 的值去重，旧实现启动时只建 1 个池。
     * 按逻辑库各建一个的后果是 14 × {@code minimumIdle=20} = 280 条连接同时涌向 MySQL，
     * 超过默认 {@code max_connections=200}（2026-11-19 S5 探针实测 60 条
     * {@code Too many connections}）。
     */
    @Test
    public void identicalPoolSpecsShareOnePool() {
        DbManager manager = DbManager.getInstance();
        // 连接池是懒建的：先把所有组里的库都访问一遍，池才会真的建出来
        for (String groupName : manager.getDbGroupNameList()) {
            manager.getDbGroup(groupName).getDbs();
        }
        assertEquals("同一物理库的多个逻辑库应只【构造】一个连接池（与外部 ConnPoolInfo 去重同语义）",
                1, manager.getPoolCreateCount());
        assertEquals("构造过的池数应等于在册池数（大于就说明有池被覆盖且没关）",
                manager.getPoolCreateCount(), manager.getPoolCount());
        assertTrue("池数不可能多于逻辑库数：pools=" + manager.getPoolCount()
                        + " dbs=" + manager.getDbNameList().size(),
                manager.getPoolCount() <= manager.getDbNameList().size());
    }

    /**
     * 共用池时，每个逻辑库仍必须看到<b>自己的</b>库名 —— 库名按借连接下发，不是池级配置。
     *
     * <p>这条是 {@link #identicalPoolSpecsShareOnePool} 的配套守卫：只测「池数=1」会把
     * 「把 catalog 写进池配置」这种写法放过去（池数仍是 1，但只有一个库的库名是对的）。
     */
    @Test
    public void sharedPoolStillSelectsEachLogicalCatalog() {
        assertCurrentDatabase("resource", DbManager.getInstance().getDbGroup("resource").getDefaultDb());
        assertCurrentDatabase("config", DbManager.getInstance().getDbGroup("config").getDefaultDb());
        assertCurrentDatabase("user", DbManager.getInstance().getDbGroup("user").getDefaultDb());
    }

    private static void assertCurrentDatabase(String expected, Db db) {
        assertNotNull("库组默认库不能为 null：" + expected, db);
        String current = db.executeQueryObject("SELECT DATABASE()", new ResultSetConvertor<String>() {
            @Override
            public String convert(java.sql.ResultSet rs) throws java.sql.SQLException {
                return rs.getString(1);
            }
        });
        assertEquals("共用连接池时每个逻辑库必须切到自己的库名：db=" + db.getName(), expected, current);
    }

    @Test
    public void idBasedGroupSelectsAWorkingDb() {        DbGroup group = DbManager.getInstance().getDbGroup("user");
        Db db = group.getDb(1L);
        assertNotNull("user 组 id=1 应选到库", db);
        assertEquals("选出来的库要真的能发 SQL", 1, db.executeQuery("SELECT 1"));
    }

    @Test
    public void unknownNamesFailLoudly() {
        try {
            DbManager.getInstance().getDb("no_such_db");
            fail("取不到库必须抛");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("no_such_db"));
        }
        try {
            DbManager.getInstance().getDbGroup("no_such_group");
            fail("取不到库组必须抛");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("no_such_group"));
        }
    }

    @Test
    public void doubleInitFailsLoudly() {
        try {
            DbManager.getInstance().init(List.of());
            fail("重复初始化必须抛（说明有人绕过了启动链）");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("已经初始化"));
        }
    }
}
