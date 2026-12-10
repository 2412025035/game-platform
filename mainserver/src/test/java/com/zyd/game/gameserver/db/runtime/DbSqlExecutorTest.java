package com.zyd.game.gameserver.db.runtime;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Properties;

import javax.sql.DataSource;

import org.junit.Before;
import org.junit.Test;

import com.zyd.game.gameserver.user.item.ItemShardTestSupport;
import com.zyd.game.jdbc.DriverManagerDataSource;
import com.zyd.game.jdbc.SqlExecutor;
import com.zyd.game.misc.item.ItemType;

/**
 * <b>{@link DbSqlExecutor} 的真实库用例</b>：{@code Db} → {@link SqlExecutor} 的语义必须与
 * {@code Jdbc} 一致，否则「换数据层」会悄悄改变业务行为（例如把「没有行」变成异常）。
 *
 * <h2>逐条对齐 {@code Jdbc}</h2>
 * <ul>
 *   <li>没有行 → {@code query} 空列表、{@code queryOne}/{@code queryLong}/{@code queryString} 为空，
 *       <b>不抛</b>；</li>
 *   <li>{@code update} 返回影响行数；</li>
 *   <li>{@code batch} 空集合返回空数组（不借连接、不抛）；</li>
 *   <li>SQL 失败必须抛，且消息里带<b>库名</b>（{@code JdbcDb} 的既有约定）——
 *       没有库名就分不清是哪个分片坏了。</li>
 * </ul>
 *
 * <p><b>夹具复用</b>：建库建表用的是 {@code user.item} 包里那份
 * {@link ItemShardTestSupport}（建表脚本只有一份 {@code db/schema/20-user_z.schema.sql}）。
 *
 * <p><b>缺省跳过</b>：没给 {@code -Dplatform.db.properties} 时跳过（与其它真库用例一致）。
 */
public class DbSqlExecutorTest {

    private static final String DB = "platform_test_item_exec";

    private SqlExecutor executor;

    @Before
    public void setUp() {
        Properties properties = ItemShardTestSupport.loadProperties();
        String url = properties.getProperty("url");
        String user = properties.getProperty("user");
        String password = properties.getProperty("password");
        DataSource admin = new DriverManagerDataSource(url, user, password);
        ItemShardTestSupport.ensureSchema(admin, DB);

        DataSource source = new DriverManagerDataSource(
                ItemShardTestSupport.withDatabase(url, DB), user, password);
        executor = new DbSqlExecutor(new JdbcDb("exec", source));
        executor.update("DELETE FROM user_item");
    }

    @Test
    public void updateThenQuerySeesTheRow() {
        int affected = executor.update(
                "INSERT INTO user_item(UserId, ItemType, DefineId, Amount, UpdatedAtMs) VALUES(?, ?, ?, ?, ?)",
                2001L, ItemType.CURRENCY.storageName(), 7, 42L, System.currentTimeMillis());
        assertEquals("插入应影响 1 行", 1, affected);

        List<Long> amounts = executor.query(
                "SELECT Amount FROM user_item WHERE UserId = ? AND ItemType = ?",
                rs -> rs.getLong("Amount"), 2001L, ItemType.CURRENCY.storageName());
        assertEquals(List.of(42L), amounts);

        assertEquals(Optional.of(42L), executor.queryOne(
                "SELECT Amount FROM user_item WHERE UserId = ?", rs -> rs.getLong("Amount"), 2001L));

        OptionalLong count = executor.queryLong(
                "SELECT COUNT(*) FROM user_item WHERE UserId = ?", 2001L);
        assertTrue("COUNT(*) 必须有值", count.isPresent());
        assertEquals(1L, count.getAsLong());

        assertEquals(Optional.of(ItemType.CURRENCY.storageName()), executor.queryString(
                "SELECT ItemType FROM user_item WHERE UserId = ?", 2001L));
    }

    @Test
    public void missingRowsAreEmptyNotThrown() {
        assertEquals(List.of(), executor.query(
                "SELECT Amount FROM user_item WHERE UserId = ?", rs -> rs.getLong("Amount"), 9999L));
        assertEquals(Optional.empty(), executor.queryOne(
                "SELECT Amount FROM user_item WHERE UserId = ?", rs -> rs.getLong("Amount"), 9999L));
        assertFalse("没有行时 queryLong 必须为空（不能折成 0，0 是合法余额）",
                executor.queryLong("SELECT Amount FROM user_item WHERE UserId = ?", 9999L).isPresent());
        assertFalse("没有行时 queryString 必须为空",
                executor.queryString("SELECT ItemType FROM user_item WHERE UserId = ?", 9999L).isPresent());
    }

    @Test
    public void batchWritesAllRows() {
        int[] counts = executor.batch(
                "INSERT INTO user_item(UserId, ItemType, DefineId, Amount, UpdatedAtMs) VALUES(?, ?, ?, ?, ?)",
                List.of(
                        new Object[] {3001L, ItemType.CURRENCY.storageName(), 7, 5L, System.currentTimeMillis()},
                        new Object[] {3002L, ItemType.CURRENCY.storageName(), 7, 6L, System.currentTimeMillis()}));
        assertEquals("两行都要写进去", 2, counts.length);
        assertEquals(2, executor.query("SELECT UserId FROM user_item WHERE UserId IN (3001, 3002)",
                rs -> rs.getLong("UserId")).size());
    }

    @Test
    public void emptyBatchDoesNotTouchTheDatabase() {
        assertArrayEquals("空批返回空数组（与 JdbcDb 同语义，不抛）", new int[0],
                executor.batch("INSERT INTO user_item(UserId) VALUES(?)", List.of()));
    }

    @Test
    public void sqlFailureIsVisibleAndNamesTheDatabase() {
        try {
            executor.query("SELECT * FROM no_such_table", rs -> rs.getLong(1));
            fail("表不存在必须抛，而不是返回空列表 —— 空列表会被读成「这个用户没有物品」");
        } catch (IllegalStateException expected) {
            assertTrue("异常消息里必须带库名（否则分不清是哪个分片坏了）：" + expected.getMessage(),
                    expected.getMessage().contains("exec"));
        }
    }
}
