package com.zyd.game.jdbc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import javax.sql.DataSource;

import org.junit.Test;

/**
 * {@link Jdbc} 的<b>事务与异常契约</b>（不需要数据库：用动态代理伪造 Connection/Statement/ResultSet）。
 *
 * <p><b>为什么这几条值得单独测</b>：它们坏了不会报错，只会悄悄改变语义 ——
 * <ul>
 *   <li>业务异常被包成 {@link DataAccessException}：调用方按类型判断（例如把
 *       {@code IllegalArgumentException} 映射成「参数非法」）的地方全部失效；</li>
 *   <li>该回滚却提交了：一次失败的发布留下半个版本；</li>
 *   <li>连接没关：池耗尽，现象是「跑一会儿就卡住」，而日志里什么都没有。</li>
 * </ul>
 * 这三条都发生在失败路径上，真实库用例很难每次都覆盖到。
 */
public class JdbcTest {

    @Test
    public void successShouldCommitRestoreAutoCommitAndClose() {
        FakeConnection fake = new FakeConnection();

        String result = new Jdbc(fake.dataSource()).inTransaction(tx -> {
            tx.update("UPDATE t SET a = ? WHERE b = ?", 1, "x");
            return "ok";
        });

        assertEquals("ok", result);
        assertTrue("成功路径必须提交", fake.committed.get());
        assertFalse("成功路径不能回滚", fake.rolledBack.get());
        assertEquals("autoCommit 必须恢复成进来时的值", 1, fake.autoCommitRestored.get());
        assertTrue("连接必须关闭（否则池会耗尽）", fake.closed.get());
    }

    @Test
    public void sqlFailureShouldBecomeDataAccessExceptionAndRollback() {
        FakeConnection fake = new FakeConnection();
        fake.failure = new SQLException("Deadlock found", "40001", 1213);

        try {
            new Jdbc(fake.dataSource()).inTransaction(tx -> {
                tx.update("UPDATE t SET a = ?", 1);
                return null;
            });
            fail("SQLException 必须翻成 DataAccessException");
        } catch (DataAccessException expected) {
            assertEquals("40001", expected.sqlState());
            assertEquals(1213, expected.errorCode());
            assertTrue("死锁类 SQLState 必须标成可重试", expected.retryable());
            assertTrue("消息里要带 SQL 片段，实际：" + expected.getMessage(),
                    expected.getMessage().contains("UPDATE t SET a = ?"));
        }
        assertTrue("失败必须回滚", fake.rolledBack.get());
        assertFalse("失败绝不能提交", fake.committed.get());
        assertTrue("失败也要关闭连接", fake.closed.get());
    }

    @Test
    public void businessFailureShouldPropagateUnwrappedAndRollback() {
        FakeConnection fake = new FakeConnection();
        IllegalArgumentException business = new IllegalArgumentException("生效区间非法");

        try {
            new Jdbc(fake.dataSource()).inTransaction(tx -> {
                throw business;
            });
            fail("业务异常必须原样抛出");
        } catch (IllegalArgumentException actual) {
            assertSame("不能被包一层（包了之后调用方按类型判断就失效）", business, actual);
        }
        assertTrue("业务异常同样要回滚", fake.rolledBack.get());
        assertFalse(fake.committed.get());
        assertTrue(fake.closed.get());
    }

    @Test
    public void queryLongShouldReturnValueAndEmptyWhenNoRow() {
        FakeConnection fake = new FakeConnection();
        fake.scalar = 42L;

        OptionalLong value = new Jdbc(fake.dataSource()).queryLong("SELECT COUNT(*) FROM t WHERE a = ?", 1);
        assertEquals(42L, value.orElse(-1));

        fake.noRows = true;
        assertFalse("没有行时必须是空，而不是 0（0 是 COUNT 的合法结果）",
                new Jdbc(fake.dataSource()).queryLong("SELECT Revision FROM t").isPresent());
    }

    @Test
    public void queryShouldMapAllRows() {
        FakeConnection fake = new FakeConnection();
        fake.rows = List.of(1L, 2L, 3L);

        List<Long> values = new Jdbc(fake.dataSource()).query("SELECT a FROM t", rs -> rs.getLong(1));

        assertEquals(List.of(1L, 2L, 3L), values);
    }

    /** 用动态代理伪造一个连接；只实现本类真正用到的方法，其余调用直接炸（免得假实现悄悄放过错误用法）。 */
    private static final class FakeConnection {

        private final AtomicBoolean committed = new AtomicBoolean();
        private final AtomicBoolean rolledBack = new AtomicBoolean();
        private final AtomicBoolean closed = new AtomicBoolean();
        private final AtomicInteger autoCommitRestored = new AtomicInteger();
        private SQLException failure;
        private long scalar = 0L;
        private boolean noRows;
        private List<Long> rows = List.of();

        private DataSource dataSource() {
            DataSource proxy = (DataSource) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[]{DataSource.class}, (self, method, args) -> {
                        if ("getConnection".equals(method.getName())) {
                            return connection();
                        }
                        throw new UnsupportedOperationException("DataSource." + method.getName());
                    });
            return proxy;
        }

        private Connection connection() {
            return (Connection) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[]{Connection.class}, (self, method, args) -> switch (method.getName()) {
                        case "getAutoCommit" -> true;
                        case "setAutoCommit" -> {
                            if (Boolean.TRUE.equals(args[0])) {
                                autoCommitRestored.incrementAndGet();
                            }
                            yield null;
                        }
                        case "commit" -> {
                            committed.set(true);
                            yield null;
                        }
                        case "rollback" -> {
                            rolledBack.set(true);
                            yield null;
                        }
                        case "close" -> {
                            closed.set(true);
                            yield null;
                        }
                        case "prepareStatement" -> statement((String) args[0]);
                        case "toString" -> "fake-connection";
                        case "hashCode" -> System.identityHashCode(self);
                        case "equals" -> self == args[0];
                        default -> throw new UnsupportedOperationException("Connection." + method.getName());
                    });
        }

        private PreparedStatement statement(String sql) {
            return (PreparedStatement) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[]{PreparedStatement.class}, (self, method, args) -> switch (method.getName()) {
                        case "executeUpdate", "executeBatch" -> {
                            if (failure != null) {
                                throw failure;
                            }
                            yield 1;
                        }
                        case "executeQuery" -> resultSet();
                        case "setObject", "setNull", "addBatch", "close" -> null;
                        case "toString" -> "fake-statement(" + sql + ")";
                        case "hashCode" -> System.identityHashCode(self);
                        case "equals" -> self == args[0];
                        default -> throw new UnsupportedOperationException("PreparedStatement." + method.getName());
                    });
        }

        private ResultSet resultSet() {
            AtomicInteger cursor = new AtomicInteger(-1);
            return (ResultSet) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[]{ResultSet.class}, (self, method, args) -> switch (method.getName()) {
                        case "next" -> {
                            if (noRows) {
                                yield false;
                            }
                            int next = cursor.incrementAndGet();
                            if (rows.isEmpty()) {
                                // 单值查询：第一行有值，第二行结束
                                yield next == 0;
                            }
                            yield next < rows.size();
                        }
                        case "getLong" -> {
                            int index = cursor.get();
                            yield rows.isEmpty() ? scalar : rows.get(index);
                        }
                        case "close" -> null;
                        case "toString" -> "fake-resultset";
                        case "hashCode" -> System.identityHashCode(self);
                        case "equals" -> self == args[0];
                        default -> throw new UnsupportedOperationException("ResultSet." + method.getName());
                    });
        }
    }
}
