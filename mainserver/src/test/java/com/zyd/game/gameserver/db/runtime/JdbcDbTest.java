package com.zyd.game.gameserver.db.runtime;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

import org.junit.AfterClass;
import org.junit.Assume;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

import com.zyd.game.jdbc.DriverManagerDataSource;

/**
 * {@link JdbcDb} 的<b>真实库</b>用例：门面上的每个方法都跑一遍真 SQL。
 *
 * <h2>为什么必须真库</h2>
 * 这一层是「业务代码与数据库之间唯一的一层」：参数绑定顺序、{@code executeBatch} 的返回值、
 * 「没有行返回 null」这些细节，用假实现测不出来 —— 而它们错了的表现是「写进去了但读不到」
 * 或「更新了 0 行却当成功」。
 *
 * <h2>怎么跑（缺省跳过）</h2>
 * {@code -Dplatform.db.properties=<仓库外的 properties>}，文件里至少要有 {@code url} / {@code user} /
 * {@code password}。用例自建表 {@code Db_JdbcDbTest} 并在结束时删掉。
 *
 * <h2>敏感性（1:1）</h2>
 * 把 {@code bind} 的 {@code i + 1} 改成 {@code i} → 第一条带参用例红（参数错位）。
 */
public class JdbcDbTest {

    private static final String PROPERTY = "platform.db.properties";

    private static final String TABLE = "Db_JdbcDbTest";

    private static JdbcDb db;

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
        db = new JdbcDb("jdbc_db_test", new DriverManagerDataSource(url,
                props.getProperty("user"), props.getProperty("password")));
        db.executeCommand("DROP TABLE IF EXISTS `" + TABLE + "`");
        db.executeCommand("CREATE TABLE `" + TABLE + "` (`Id` BIGINT NOT NULL PRIMARY KEY, `Name` VARCHAR(32) NOT NULL)");
    }

    @AfterClass
    public static void tearDown() {
        if (db != null) {
            try {
                db.executeCommand("DROP TABLE IF EXISTS `" + TABLE + "`");
            } catch (Throwable ignore) {
                // 用例自己建的表自己删；删不掉不该把用例判成失败
            }
            db = null;
        }
    }

    /** 每条用例从空表开始：JUnit 的方法顺序不定，共享表会让「数行数」的断言互相踩。 */
    @Before
    public void clearTable() {
        db.executeCommand("DELETE FROM `" + TABLE + "`");
    }

    private static String insertSql() {
        return "INSERT INTO `" + TABLE + "` (`Id`, `Name`) VALUES (?, ?)";
    }

    @Test
    public void commandWithParamsBindsInOrder() {
        assertEquals(1, db.executeCommand(insertSql(), new Object[]{1L, "alpha"}));
        assertEquals(1, db.executeCommand(insertSql(), new Object[]{2L, "beta"}));
    }

    @Test
    public void queryObjectListReturnsAllRows() {
        assertEquals(1, db.executeCommand(insertSql(), new Object[]{10L, "a"}));
        assertEquals(1, db.executeCommand(insertSql(), new Object[]{11L, "b"}));
        ArrayList<String> names = db.executeQueryObjectList(
                "SELECT `Name` FROM `" + TABLE + "` WHERE `Id` >= ? ORDER BY `Id`",
                new Object[]{10L}, ResultSetConvertor.STRING);
        assertEquals(2, names.size());
        assertEquals("a", names.get(0));
        assertEquals("b", names.get(1));
    }

    @Test
    public void queryObjectWithoutRowsReturnsNull() {
        assertNull("没有行必须返回 null（不是抛，也不是空对象）",
                db.executeQueryObject("SELECT `Name` FROM `" + TABLE + "` WHERE `Id` = ?",
                        new Object[]{999_999L}, ResultSetConvertor.STRING));
    }

    @Test
    public void queryWithVisitorSeesEveryRow() {
        assertEquals(1, db.executeCommand(insertSql(), new Object[]{20L, "x"}));
        assertEquals(1, db.executeCommand(insertSql(), new Object[]{21L, "y"}));
        final List<String> seen = new ArrayList<String>();
        int rows = db.executeQuery("SELECT `Name` FROM `" + TABLE + "` WHERE `Id` >= ? ORDER BY `Id`",
                new Object[]{20L}, rs -> seen.add(rs.getString(1)));
        assertEquals(2, rows);
        assertEquals(List.of("x", "y"), seen);
    }

    @Test
    public void queryWithoutVisitorCountsRows() {
        assertEquals(1, db.executeCommand(insertSql(), new Object[]{30L, "z"}));
        assertEquals(1, db.executeQuery("SELECT `Name` FROM `" + TABLE + "` WHERE `Id` = ?", new Object[]{30L},
                null));
    }

    @Test
    public void batchCommandReturnsPerStatementCounts() {
        List<Object[]> params = new ArrayList<Object[]>();
        params.add(new Object[]{40L, "p"});
        params.add(new Object[]{41L, "q"});
        int[] counts = db.executeCommand(insertSql(), params);
        assertEquals("批量返回的是逐条计数（与替换前一致）", 2, counts.length);
        assertEquals(1, counts[0]);
        assertEquals(1, counts[1]);
    }

    @Test
    public void masterDbCommandsIsThis() {
        assertSame("本工程只连主库：getMasterDbCommands() 必须返回自身", db, db.getMasterDbCommands());
        assertEquals("jdbc_db_test", db.getName());
    }

    @Test
    public void sqlFailureIsLoudAndNamesTheDatabase() {
        try {
            db.executeCommand("SELECT * FROM NoSuchTable_For_JdbcDbTest");
            fail("SQL 失败必须抛，不能返回 0 假装成功");
        } catch (IllegalStateException expected) {
            assertTrue("消息要带库名：" + expected.getMessage(), expected.getMessage().contains("jdbc_db_test"));
            assertTrue("消息要带 SQL：" + expected.getMessage(),
                    expected.getMessage().contains("NoSuchTable_For_JdbcDbTest"));
        }
    }
}
