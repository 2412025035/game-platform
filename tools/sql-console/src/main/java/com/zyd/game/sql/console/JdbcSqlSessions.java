package com.zyd.game.sql.console;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * {@link SqlSessions} 的 JDBC 实现：每个 {@code profileId} 一条常驻连接，一把锁保证同一连接串行。
 *
 * <h2>驱动怎么找</h2>
 * <ul>
 *   <li>连接配置里没填驱动类名：由 {@link DriverManager} 按 URL 前缀找已注册的驱动
 *       （默认打包的 MariaDB 驱动会通过 ServiceLoader 自动注册）；</li>
 *   <li>填了：先 {@code Class.forName}（触发驱动的静态注册），再连 ——
 *       这是「换 MySQL 原生驱动」的路径：把 jar 放进发行包 {@code lib/}，填
 *       {@code com.mysql.cj.jdbc.Driver}。</li>
 * </ul>
 *
 * <h2>URL 注意</h2>
 * MariaDB 3.x 驱动只认 {@code jdbc:mariadb://}；连 MySQL 服务器用 {@code jdbc:mysql://} 时
 * 必须带 {@code permitMysqlScheme=true}（实测见 game-platform/pom.xml 里 mariadb 依赖的注释）。
 *
 * <h2>并发</h2>
 * {@link #sessions} 是并发安全的；每条连接的 {@link Session#lock} 保证同一连接上的
 * {@code connect / execute / disconnect} 串行。不同连接互不影响。
 */
public final class JdbcSqlSessions implements SqlSessions {

    /** 单条连接容器：连接本身 + 保护它的锁。 */
    private static final class Session {
        private final ReentrantLock lock = new ReentrantLock();
        private Connection connection;
    }

    private final Map<String, Session> sessions = new ConcurrentHashMap<String, Session>();

    @Override
    public ConnectInfo connect(ConnectionProfile profile) {
        if (profile == null || profile.getId() == null || profile.getId().isEmpty()) {
            throw new IllegalArgumentException("连接配置缺少 id");
        }
        Session session = sessions.computeIfAbsent(profile.getId(), id -> new Session());
        session.lock.lock();
        try {
            if (session.connection != null && !session.connection.isClosed()) {
                return infoOf(session.connection);
            }
            closeQuietly(session.connection);
            session.connection = open(profile);
            return infoOf(session.connection);
        } catch (SQLException e) {
            throw new IllegalStateException("连接失败：" + describe(e), e);
        } finally {
            session.lock.unlock();
        }
    }

    @Override
    public void disconnect(String profileId) {
        Session session = sessions.remove(profileId);
        if (session == null) {
            return;
        }
        session.lock.lock();
        try {
            closeQuietly(session.connection);
            session.connection = null;
        } finally {
            session.lock.unlock();
        }
    }

    @Override
    public boolean isConnected(String profileId) {
        Session session = sessions.get(profileId);
        if (session == null) {
            return false;
        }
        session.lock.lock();
        try {
            if (session.connection == null) {
                return false;
            }
            if (session.connection.isClosed()) {
                closeQuietly(session.connection);
                session.connection = null;
                return false;
            }
            return true;
        } catch (SQLException e) {
            closeQuietly(session.connection);
            session.connection = null;
            return false;
        } finally {
            session.lock.unlock();
        }
    }

    @Override
    public String currentDatabase(String profileId) {
        Session session = sessions.get(profileId);
        if (session == null) {
            return "";
        }
        session.lock.lock();
        try {
            if (session.connection == null || session.connection.isClosed()) {
                return "";
            }
            return nullToEmpty(session.connection.getCatalog());
        } catch (SQLException e) {
            return "";
        } finally {
            session.lock.unlock();
        }
    }

    @Override
    public Execution execute(String profileId, String sql, int maxRows, int timeoutSeconds) {
        List<String> statements = SqlTextSplitter.split(sql);
        if (statements.isEmpty()) {
            throw new IllegalArgumentException("没有可执行的语句");
        }
        Session session = sessions.get(profileId);
        if (session == null) {
            throw new IllegalStateException("尚未连接：请先在左侧选择连接并点「连接」");
        }
        session.lock.lock();
        try {
            if (session.connection == null || session.connection.isClosed()) {
                throw new IllegalStateException("连接已断开：请重新连接");
            }
            return run(session.connection, statements, maxRows, timeoutSeconds);
        } catch (SQLException e) {
            throw new IllegalStateException("执行失败：" + describe(e), e);
        } finally {
            session.lock.unlock();
        }
    }

    @Override
    public void stream(String profileId, String sql, CsvStream sink) throws java.io.IOException {
        Session session = sessions.get(profileId);
        if (session == null) {
            throw new IllegalStateException("尚未连接：请重新连接后再导出");
        }
        session.lock.lock();
        try {
            if (session.connection == null || session.connection.isClosed()) {
                throw new IllegalStateException("连接已断开：请重新连接后再导出");
            }
            streamStatements(session.connection, sql, sink);
        } catch (SQLException e) {
            throw new IllegalStateException("导出失败：" + describe(e), e);
        } finally {
            session.lock.unlock();
        }
    }

    /**
     * 流式读取：不开 {@code maxRows}，按行交给 sink。
     *
     * <p>{@code setFetchSize(Integer.MIN_VALUE)} 是 MySQL / MariaDB 驱动的流式开关
     * （默认会把整个结果集读进客户端内存）。流式期间这条连接只能读这一个结果集，
     * 所以调用方持有会话锁直到读完 —— 与 {@link #execute} 的串行约定一致。
     */
    private static void streamStatements(Connection connection, String sql, CsvStream sink)
            throws SQLException, java.io.IOException {
        List<String> statements = SqlTextSplitter.split(sql);
        if (statements.size() != 1) {
            throw new IllegalArgumentException("导出只接受单条查询语句（收到 " + statements.size() + " 条）");
        }
        try (Statement statement = connection.createStatement()) {
            statement.setFetchSize(Integer.MIN_VALUE);
            statement.setMaxRows(0);
            if (!statement.execute(statements.get(0))) {
                throw new IllegalArgumentException("这条语句没有查询结果，不能导出 CSV");
            }
            try (ResultSet resultSet = statement.getResultSet()) {
                ResultSetMetaData meta = resultSet.getMetaData();
                int columnCount = meta.getColumnCount();
                List<String> columns = new ArrayList<String>(columnCount);
                for (int i = 1; i <= columnCount; i++) {
                    columns.add(meta.getColumnLabel(i));
                }
                sink.start(columns);
                List<String> row = new ArrayList<String>(columnCount);
                while (resultSet.next()) {
                    row.clear();
                    for (int i = 1; i <= columnCount; i++) {
                        row.add(readCell(resultSet, i, true));
                    }
                    sink.row(row);
                }
            }
        }
    }

    @Override
    public void close() {
        for (String profileId : new ArrayList<String>(sessions.keySet())) {
            disconnect(profileId);
        }
    }

    // ------------------------------------------------------------------ 执行

    private static Execution run(Connection connection, List<String> statements,
                                 int maxRows, int timeoutSeconds) throws SQLException {
        long started = System.nanoTime();
        List<StatementResult> results = new ArrayList<StatementResult>();
        int failedIndex = -1;
        String error = null;
        for (int i = 0; i < statements.size(); i++) {
            String statement = statements.get(i);
            long statementStarted = System.nanoTime();
            try {
                results.addAll(executeOne(connection, i, statement, maxRows, timeoutSeconds, statementStarted));
            } catch (SQLException e) {
                // 一条失败就停：继续执行后面的语句只会把真正的原因埋进第二层错误里。
                error = describe(e);
                failedIndex = i;
                results.add(new StatementResult(i, statement, elapsedMs(statementStarted),
                        null, null, -1, false, error));
                break;
            }
        }
        String database = nullToEmpty(connection.getCatalog());
        return new Execution(results, database, elapsedMs(started), failedIndex, error);
    }

    /**
     * 执行单条语句。JDBC 允许一条语句返回多个结果集 / 更新计数（{@code getMoreResults()}），
     * 按 JDBC 文档的标准循环把它们逐个取出；{@code updateCount == -1} 且 {@code hasResult == false}
     * 表示没有更多结果。
     */
    private static List<StatementResult> executeOne(Connection connection, int index, String sql,
                                                    int maxRows, int timeoutSeconds, long started)
            throws SQLException {
        List<StatementResult> results = new ArrayList<StatementResult>();
        try (Statement statement = connection.createStatement()) {
            if (timeoutSeconds > 0) {
                statement.setQueryTimeout(timeoutSeconds);
            }
            // 多取一行用于判断「是否还有更多」：直接 setMaxRows(maxRows) 会静默截断，
            // 页面就分不清「正好这么多行」和「还有更多」。
            statement.setMaxRows(maxRows + 1);
            boolean hasResult = statement.execute(sql);
            int guard = 0;
            while (true) {
                // 驱动必须让 getMoreResults 之后的 getUpdateCount 返回 -1（没有更多结果）。
                // 实测过一个不重置计数的替身驱动会让这个循环无限增长结果集直到 OOM；
                // 真驱动按规范实现，但「挂住并吃满内存」比「明确报错」糟得多，所以加一道上限。
                if (++guard > 100) {
                    throw new SQLException("同一条语句返回了超过 100 个结果集，已中止（驱动行为异常）");
                }
                if (hasResult) {
                    try (ResultSet resultSet = statement.getResultSet()) {
                        results.add(readResultSet(resultSet, index, sql, maxRows, started));
                    }
                } else {
                    int updateCount = statement.getUpdateCount();
                    if (updateCount == -1) {
                        break;
                    }
                    results.add(new StatementResult(index, sql, elapsedMs(started),
                            null, null, updateCount, false, null));
                }
                hasResult = statement.getMoreResults();
            }
        }
        return results;
    }

    private static StatementResult readResultSet(ResultSet resultSet, int index, String sql,
                                                 int maxRows, long started) throws SQLException {
        ResultSetMetaData meta = resultSet.getMetaData();
        int columnCount = meta.getColumnCount();
        List<String> columns = new ArrayList<String>(columnCount);
        for (int i = 1; i <= columnCount; i++) {
            columns.add(meta.getColumnLabel(i));
        }
        List<List<String>> rows = new ArrayList<List<String>>();
        boolean truncated = false;
        while (resultSet.next()) {
            if (rows.size() >= maxRows) {
                truncated = true;
                break;
            }
            List<String> row = new ArrayList<String>(columnCount);
            for (int i = 1; i <= columnCount; i++) {
                row.add(readCell(resultSet, i, false));
            }
            rows.add(row);
        }
        return new StatementResult(index, sql, elapsedMs(started), columns, rows, -1, truncated, null);
    }

    /** 单元格转字符串；单个单元格读失败不拖垮整条语句（记录原因，继续读其它列）。 */
    private static String readCell(ResultSet resultSet, int column, boolean forExport) {
        try {
            Object value = resultSet.getObject(column);
            if (value == null) {
                return null;
            }
            if (value instanceof byte[] bytes) {
                // 页面预览只给前 32 字节（避免一行 JSON 塞进几十 MB）；
                // 导出必须保数据，写完整十六进制。
                return forExport ? hexAll(bytes) : hexPreview(bytes);
            }
            String text = String.valueOf(value);
            // 预览截断长文本；导出不截断 —— 导出的意义就是把值原样带走。
            return forExport ? text : clip(text);
        } catch (SQLException e) {
            return "<读取失败：" + describe(e) + ">";
        }
    }

    /** 二进制列不把整个 BLOB 搬进页面：给前 32 字节的十六进制与总长度。 */
    private static String hexPreview(byte[] bytes) {
        int shown = Math.min(bytes.length, 32);
        StringBuilder text = new StringBuilder(shown * 2 + 24);
        for (int i = 0; i < shown; i++) {
            text.append(Character.forDigit((bytes[i] >> 4) & 0xF, 16));
            text.append(Character.forDigit(bytes[i] & 0xF, 16));
        }
        if (bytes.length > shown) {
            text.append("…");
        }
        text.append("（共 ").append(bytes.length).append(" 字节）");
        return text.toString();
    }

    /** 导出用：完整十六进制（{@code 0x...}），不丢字节。 */
    private static String hexAll(byte[] bytes) {
        StringBuilder text = new StringBuilder(bytes.length * 2 + 2);
        text.append("0x");
        for (byte value : bytes) {
            text.append(Character.forDigit((value >> 4) & 0xF, 16));
            text.append(Character.forDigit(value & 0xF, 16));
        }
        return text.toString();
    }

    /** 长文本截断，避免一行 JSON 里塞进几百 KB。 */
    private static String clip(String value) {
        int limit = 4000;
        if (value.length() <= limit) {
            return value;
        }
        return value.substring(0, limit) + "…（截断，共 " + value.length() + " 字符）";
    }

    // ------------------------------------------------------------------ 连接

    private static Connection open(ConnectionProfile profile) throws SQLException {
        String driverClass = profile.getDriverClass() == null ? "" : profile.getDriverClass().trim();
        if (!driverClass.isEmpty()) {
            try {
                Class.forName(driverClass);
            } catch (ClassNotFoundException e) {
                throw new IllegalStateException("找不到驱动类 " + driverClass
                        + "：把驱动 jar 放进发行包的 lib/ 目录（源码树布局放进 target/ 的 classpath）", e);
            }
        }
        // 登录超时是 DriverManager 的全局设置（进程级）。本工具是单用户本地进程，
        // 设一次即可；真要按连接区分超时，请在 URL 里写 connectTimeout。
        DriverManager.setLoginTimeout(10);
        Connection connection = DriverManager.getConnection(
                profile.getUrl(), profile.getUser(), profile.getPassword());
        connection.setAutoCommit(true);
        return connection;
    }

    private static ConnectInfo infoOf(Connection connection) throws SQLException {
        String database = nullToEmpty(connection.getCatalog());
        String server;
        try {
            var meta = connection.getMetaData();
            server = meta.getDatabaseProductName() + " " + meta.getDatabaseProductVersion();
        } catch (SQLException e) {
            server = "";
        }
        return new ConnectInfo(database, server);
    }

    private static void closeQuietly(Connection connection) {
        if (connection == null) {
            return;
        }
        try {
            connection.close();
        } catch (SQLException ignored) {
            // 关闭失败没有可采取的动作；连接对象马上会被丢弃。
        }
    }

    // ------------------------------------------------------------------ 杂项

    private static long elapsedMs(long startedNanos) {
        return Math.max(0L, (System.nanoTime() - startedNanos) / 1_000_000L);
    }

    private static String describe(SQLException e) {
        String state = e.getSQLState();
        StringBuilder text = new StringBuilder();
        text.append(e.getMessage() == null ? e.toString() : e.getMessage());
        if (state != null && !state.isEmpty()) {
            text.append("（SQLState ").append(state);
            if (e.getErrorCode() != 0) {
                text.append("，错误码 ").append(e.getErrorCode());
            }
            text.append('）');
        } else if (e.getErrorCode() != 0) {
            text.append("（错误码 ").append(e.getErrorCode()).append('）');
        }
        return text.toString();
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }
}
