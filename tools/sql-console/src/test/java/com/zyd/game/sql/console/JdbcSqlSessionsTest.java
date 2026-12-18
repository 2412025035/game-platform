package com.zyd.game.sql.console;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.DriverPropertyInfo;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.logging.Logger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * {@link JdbcSqlSessions} 的执行循环：多语句、截断、失败即停、更新计数、断开。
 *
 * <h2>为什么用动态代理而不是真库</h2>
 * 本机 MySQL 的口令不在仓库里（见 game-platform/docs/reference/database-schema.md §2），用例不能依赖它。
 * 这里用一个只在 {@code jdbc:stub:} 上应答的 {@link Driver} 替身，把「脚本里写什么、
 * 结果集长什么样」直接喂给被测代码 —— 覆盖的正是最容易写错的那段 JDBC 循环。
 */
public class JdbcSqlSessionsTest {

    /** 脚本里的一条语句的预期：查询、更新或失败。 */
    private record Rows(List<String> columns, List<List<String>> rows) {
    }

    private record Update(int count) {
    }

    private record Fail(SQLException error) {
    }

    private final Map<String, Object> script = new LinkedHashMap<String, Object>();
    private final List<String> executed = new ArrayList<String>();
    private StubDriver driver;
    private JdbcSqlSessions sessions;
    private ConnectionProfile profile;

    @Before
    public void setUp() throws Exception {
        driver = new StubDriver(script, executed);
        DriverManager.registerDriver(driver);
        sessions = new JdbcSqlSessions();
        profile = new ConnectionProfile();
        profile.setId("p1");
        profile.setName("stub");
        profile.setUrl("jdbc:stub:testdb");
        profile.setUser("u");
        profile.setPassword("p");
    }

    @After
    public void tearDown() throws Exception {
        sessions.close();
        DriverManager.deregisterDriver(driver);
    }

    @Test
    public void executesQueryAndUpdateInOrder() {
        script.put("select a", new Rows(List.of("a", "b"), List.of(List.of("1", "2"))));
        script.put("update t", new Update(7));

        SqlSessions.Execution execution = run("select a; update t");

        assertTrue(execution.error() == null);
        assertEquals("stubdb", execution.database());
        assertEquals(2, execution.statements().size());

        StatementResult query = execution.statements().get(0);
        assertTrue(query.isQuery());
        assertEquals(List.of("a", "b"), query.columns());
        assertEquals(List.of(List.of("1", "2")), query.rows());
        assertFalse(query.truncated());

        StatementResult update = execution.statements().get(1);
        assertFalse(update.isQuery());
        assertEquals(7, update.updateCount());
    }

    @Test
    public void truncatesBeyondMaxRows() {
        script.put("select big", new Rows(List.of("v"),
                List.of(List.of("1"), List.of("2"), List.of("3"))));

        SqlSessions.Execution execution = run("select big", 2);

        StatementResult result = execution.statements().get(0);
        assertEquals(2, result.rows().size());
        assertTrue(result.truncated());
    }

    @Test
    public void failureStopsRemainingStatements() {
        script.put("select a", new Rows(List.of("a"), List.of(List.of("1"))));
        script.put("bad", new Fail(new SQLException("boom", "42000", 1064)));
        script.put("select b", new Rows(List.of("b"), List.of(List.of("2"))));

        SqlSessions.Execution execution = run("select a; bad; select b");

        assertEquals(1, execution.failedIndex());
        assertTrue(execution.error().contains("boom"));
        assertTrue(execution.error().contains("42000"));
        assertEquals(2, execution.statements().size());
        assertEquals(2, executed.size());
        assertFalse(executed.contains("select b"));
    }

    @Test
    public void nullAndBinaryCellsAreRendered() {
        List<List<String>> rows = new ArrayList<List<String>>();
        List<String> row = new ArrayList<String>();
        row.add(null);
        row.add("plain");
        rows.add(row);
        script.put("select c", new Rows(List.of("n", "s"), rows));

        SqlSessions.Execution execution = run("select c");
        List<String> cells = execution.statements().get(0).rows().get(0);
        assertNull(cells.get(0));
        assertEquals("plain", cells.get(1));
    }

    @Test
    public void executeWithoutConnectionIsRejected() {
        try {
            sessions.execute("p1", "select 1", 100, 10);
            fail("未连接应当报错");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage().contains("尚未连接"));
        }
    }

    @Test
    public void disconnectClosesConnection() {
        sessions.connect(profile);
        assertTrue(sessions.isConnected("p1"));
        sessions.disconnect("p1");
        assertFalse(sessions.isConnected("p1"));
    }

    @Test
    public void emptyScriptIsRejected() {
        sessions.connect(profile);
        try {
            sessions.execute("p1", "  -- 只有注释\n", 100, 10);
            fail("没有可执行语句应当报错");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("没有可执行"));
        }
    }

    @Test
    public void streamReadsAllRowsWithoutClipping() throws Exception {
        String longText = "x".repeat(5000);
        script.put("select long", new Rows(List.of("v"), List.of(List.of(longText))));
        sessions.connect(profile);

        List<String> columns = new ArrayList<String>();
        List<List<String>> rows = new ArrayList<List<String>>();
        sessions.stream("p1", "select long", new SqlSessions.CsvStream() {
            @Override
            public void start(List<String> names) {
                columns.addAll(names);
            }

            @Override
            public void row(List<String> cells) {
                rows.add(new ArrayList<String>(cells));
            }
        });

        assertEquals(List.of("v"), columns);
        assertEquals(1, rows.size());
        // 导出不截断长文本（页面预览才会截到 4000 字符）。
        assertEquals(longText.length(), rows.get(0).get(0).length());
    }

    @Test
    public void streamRejectsNonQuery() throws Exception {
        script.put("update t", new Update(3));
        sessions.connect(profile);
        try {
            sessions.stream("p1", "update t", new SqlSessions.CsvStream() {
                @Override
                public void start(List<String> columns) {
                }

                @Override
                public void row(List<String> cells) {
                }
            });
            fail("更新语句没有结果集");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("没有查询结果"));
        }
    }

    @Test
    public void streamRejectsMultiStatementText() throws Exception {
        sessions.connect(profile);
        try {
            sessions.stream("p1", "select a; select b", new SqlSessions.CsvStream() {
                @Override
                public void start(List<String> columns) {
                }

                @Override
                public void row(List<String> cells) {
                }
            });
            fail("导出只接受单条查询");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("单条查询"));
        }
    }

    private SqlSessions.Execution run(String sql) {
        return run(sql, 100);
    }

    private SqlSessions.Execution run(String sql, int maxRows) {
        sessions.connect(profile);
        return sessions.execute("p1", sql, maxRows, 10);
    }

    // ------------------------------------------------------------------ 替身驱动

    /** 只在 {@code jdbc:stub:} 上应答的驱动；所有 JDBC 对象都是动态代理。 */
    private static final class StubDriver implements Driver {

        private final Map<String, Object> script;
        private final List<String> executed;
        private boolean closed;

        StubDriver(Map<String, Object> script, List<String> executed) {
            this.script = script;
            this.executed = executed;
        }

        @Override
        public Connection connect(String url, Properties info) throws SQLException {
            if (!acceptsURL(url)) {
                return null;
            }
            Handler connection = new Handler("Connection");
            connection.on("getCatalog", args -> "stubdb");
            connection.on("setAutoCommit", args -> null);
            connection.on("isClosed", args -> closed);
            connection.on("close", args -> {
                closed = true;
                return null;
            });
            connection.on("getMetaData", args -> metadataProxy());
            connection.on("createStatement", args -> statementProxy());
            return proxy(Connection.class, connection);
        }

        private Object statementProxy() {
            State state = new State();
            Handler handler = new Handler("Statement");
            handler.on("setQueryTimeout", args -> null);
            handler.on("setMaxRows", args -> null);
            handler.on("close", args -> null);
            handler.on("execute", args -> {
                String sql = (String) args[0];
                executed.add(sql);
                Object result = script.get(sql);
                if (result == null) {
                    throw new SQLException("脚本里没有这条语句：" + sql);
                }
                if (result instanceof Fail fail) {
                    throw fail.error();
                }
                if (result instanceof Update update) {
                    state.hasResult = false;
                    state.updateCount = update.count();
                } else {
                    state.hasResult = true;
                    state.updateCount = -1;
                    state.rows = (Rows) result;
                    state.cursor = -1;
                }
                return state.hasResult;
            });
            handler.on("getResultSet", args -> state.hasResult ? resultSetProxy(state) : null);
            handler.on("getUpdateCount", args -> state.updateCount);
            // JDBC 语义：getMoreResults 会关闭当前结果并把「下一条」的计数置为 -1（没有下一条）。
            handler.on("getMoreResults", args -> {
                state.hasResult = false;
                state.updateCount = -1;
                return false;
            });
            return proxy(Statement.class, handler);
        }

        private Object resultSetProxy(State state) {
            Handler handler = new Handler("ResultSet");
            handler.on("getMetaData", args -> metaProxy(state.rows));
            handler.on("next", args -> {
                state.cursor++;
                return state.cursor < state.rows.rows().size();
            });
            handler.on("getObject", args -> {
                int column = (Integer) args[0];
                return state.rows.rows().get(state.cursor).get(column - 1);
            });
            handler.on("close", args -> null);
            return proxy(ResultSet.class, handler);
        }

        private Object metaProxy(Rows rows) {
            Handler handler = new Handler("ResultSetMetaData");
            handler.on("getColumnCount", args -> rows.columns().size());
            handler.on("getColumnLabel", args -> rows.columns().get((Integer) args[0] - 1));
            return proxy(ResultSetMetaData.class, handler);
        }

        private Object metadataProxy() {
            Handler handler = new Handler("DatabaseMetaData");
            handler.on("getDatabaseProductName", args -> "StubDB");
            handler.on("getDatabaseProductVersion", args -> "1.0");
            return proxy(java.sql.DatabaseMetaData.class, handler);
        }

        @Override
        public boolean acceptsURL(String url) {
            return url != null && url.startsWith("jdbc:stub:");
        }

        @Override
        public DriverPropertyInfo[] getPropertyInfo(String url, Properties info) {
            return new DriverPropertyInfo[0];
        }

        @Override
        public int getMajorVersion() {
            return 1;
        }

        @Override
        public int getMinorVersion() {
            return 0;
        }

        @Override
        public boolean jdbcCompliant() {
            return false;
        }

        @Override
        public Logger getParentLogger() {
            return Logger.getGlobal();
        }
    }

    /** 一条语句的执行状态（游标、结果集、更新计数）。 */
    private static final class State {
        private Rows rows;
        private boolean hasResult;
        private int updateCount = -1;
        private int cursor = -1;
    }

    @FunctionalInterface
    private interface Action {
        Object apply(Object[] args) throws Exception;
    }

    private static final class Handler implements InvocationHandler {
        private final String label;
        private final Map<String, Action> actions = new HashMap<String, Action>();

        Handler(String label) {
            this.label = label;
        }

        Handler on(String method, Action action) {
            actions.put(method, action);
            return this;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            if (method.getDeclaringClass() == Object.class) {
                switch (method.getName()) {
                    case "toString":
                        return label;
                    case "hashCode":
                        return System.identityHashCode(proxy);
                    case "equals":
                        return proxy == args[0];
                    default:
                        return null;
                }
            }
            Action action = actions.get(method.getName());
            if (action != null) {
                return action.apply(args);
            }
            Class<?> type = method.getReturnType();
            if (type == boolean.class) {
                return false;
            }
            if (type == int.class) {
                return 0;
            }
            if (type == long.class) {
                return 0L;
            }
            if (type == short.class) {
                return (short) 0;
            }
            if (type == byte.class) {
                return (byte) 0;
            }
            if (type == float.class) {
                return 0f;
            }
            if (type == double.class) {
                return 0d;
            }
            if (type == char.class) {
                return (char) 0;
            }
            return null;
        }
    }

    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(StubDriver.class.getClassLoader(),
                new Class<?>[]{type}, handler));
    }
}
