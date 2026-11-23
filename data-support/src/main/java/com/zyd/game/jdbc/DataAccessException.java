package com.zyd.game.jdbc;

/**
 * 数据库访问失败（{@link java.sql.SQLException} 的运行时包装）。
 *
 * <p><b>为什么必须带 SQLState / errorCode</b>：这两个值决定「怎么处置」——
 * {@code 40001}（死锁/串行化失败）可以重试，{@code 23505}（唯一键冲突）是业务冲突，
 * {@code 42S02}（表不存在）是部署问题。只留一句 message，排查时只能靠猜。
 *
 * <p><b>为什么保留 SQL 片段</b>：失败信息里没有 SQL，就只能去代码里找「哪个 DAO 的哪条语句」，
 * 而并发/部署类问题往往发生在少数几条语句上。片段截断到 200 字符，避免日志被大 SQL 淹没。
 */
public class DataAccessException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private static final int SQL_SNIPPET_LIMIT = 200;

    private final String sqlState;
    private final int errorCode;
    private final String sql;

    public DataAccessException(String message, String sql, String sqlState, int errorCode, Throwable cause) {
        super(message, cause);
        this.sql = sql;
        this.sqlState = sqlState;
        this.errorCode = errorCode;
    }

    /** 数据库返回的 SQLState（驱动可能给 null）。 */
    public String sqlState() {
        return sqlState;
    }

    /** 数据库返回的错误码（各库语义不同，仅用于定位）。 */
    public int errorCode() {
        return errorCode;
    }

    /** 出错的 SQL（已截断；可能为 null）。 */
    public String sql() {
        return sql;
    }

    /** 是否值得重试（串行化失败 / 死锁）。 */
    public boolean retryable() {
        return "40001".equals(sqlState) || "40P01".equals(sqlState);
    }

    static String snippet(String sql) {
        if (sql == null) {
            return "";
        }
        String oneLine = sql.replaceAll("\\s+", " ").trim();
        return oneLine.length() <= SQL_SNIPPET_LIMIT ? oneLine : oneLine.substring(0, SQL_SNIPPET_LIMIT) + "…";
    }
}
