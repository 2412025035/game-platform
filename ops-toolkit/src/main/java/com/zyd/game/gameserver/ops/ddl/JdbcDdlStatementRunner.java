package com.zyd.game.gameserver.ops.ddl;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Objects;

/**
 * {@link DdlStatementRunner} 的生产实现：一条连接、{@code setCatalog(库)}、逐条 {@code execute}。
 *
 * <h2>为什么用 {@code setCatalog} 而不是改 URL</h2>
 * 连接 URL 来自资源库（{@code jdbc:mysql://host:port/}），拼接库名要处理查询参数顺序；
 * 而 {@code Connection.setCatalog} 就是 {@code USE <库>}，由驱动处理。库不存在时它<b>立刻</b>失败，
 * 比「CREATE TABLE 落到了错误的库」安全得多。
 *
 * <h2>为什么失败消息要带语句序号</h2>
 * 一个脚本可能有几十条语句。只报 {@code Table already exists} 无法定位是哪一条 ——
 * 而幂等脚本里恰好大量出现「已经存在」这类被容忍的情况，运维需要区分
 * 「预期内的 already exists」与「真的写错了」。
 *
 * <h2>为什么任何 {@code USE} 都拒绝</h2>
 * 目标库由调用方决定（{@code --scope} 或文件名里的 target），执行器先 {@code setCatalog(库)} 再逐条执行。
 * 脚本里一条 {@code USE} 会把连接切走，后续的 {@code CREATE TABLE} 就落到另一个库上 ——
 * 报告写的是 user_z7、实际改的是 platform_x，而且不报错。
 * 所以这里不再区分「同库的 USE 可以放行」：脚本里出现 {@code USE} 一律失败，
 * 让「库由谁决定」只有一处答案。
 *
 * <p><b>并发</b>：无状态（只持连接工厂），可共享。
 */
public final class JdbcDdlStatementRunner implements DdlStatementRunner {

    /** 消息里截取的语句长度上限（太长会把报告撑爆，太短又定位不到）。 */
    private static final int STATEMENT_PREVIEW_LENGTH = 160;

    private final JdbcConnectionFactory connectionFactory;

    public JdbcDdlStatementRunner(JdbcConnectionFactory connectionFactory) {
        this.connectionFactory = Objects.requireNonNull(connectionFactory, "connectionFactory");
    }

    @Override
    public void run(DdlInstance instance, String database, List<String> statements) throws Exception {
        try (Connection connection = connectionFactory.open(instance)) {
            try {
                connection.setCatalog(database);
            } catch (SQLException e) {
                throw new SQLException("<JdbcDdlStatementRunner> 切不到库 " + database
                        + "（库不存在或账号没权限）：instance=" + instance.displayName(), e);
            }
            for (int index = 0; index < statements.size(); index++) {
                String statement = statements.get(index);
                String useTarget = useTarget(statement);
                if (useTarget != null) {
                    throw new SQLException("<JdbcDdlStatementRunner> 第 " + (index + 1) + "/"
                            + statements.size() + " 条语句是 USE：db=" + database
                            + " use=" + useTarget + " instance=" + instance.displayName()
                            + " sql=" + preview(statement)
                            + "。脚本里不要写 USE —— 目标库由 --scope / 文件名里的 target 决定，"
                            + "让脚本自己切库会让「报告写 A、实际改 B」且不报错");
                }
                try (Statement jdbcStatement = connection.createStatement()) {
                    jdbcStatement.execute(statement);
                } catch (SQLException e) {
                    throw new SQLException("<JdbcDdlStatementRunner> 第 " + (index + 1) + "/"
                            + statements.size() + " 条语句失败：db=" + database
                            + " instance=" + instance.displayName()
                            + " sql=" + preview(statement), e);
                }
            }
        }
    }

    /**
     * 语句若是 {@code USE <库>}，返回库名（去掉反引号 / 引号 / 结尾分号）；否则 {@code null}。
     *
     * <p>只认「整条语句就是 USE」这一种形态（{@code USE db} / {@code USE `db`}）。
     * 不做完整 SQL 解析：本工具的脚本是人工维护的幂等 DDL，{@code USE} 不会出现在子查询里。
     */
    static String useTarget(String statement) {
        if (statement == null) {
            return null;
        }
        String trimmed = statement.trim();
        if (trimmed.length() < 4 || !trimmed.regionMatches(true, 0, "use", 0, 3)
                || !Character.isWhitespace(trimmed.charAt(3))) {
            return null;
        }
        String rest = trimmed.substring(4).trim();
        if (rest.endsWith(";")) {
            rest = rest.substring(0, rest.length() - 1).trim();
        }
        if (rest.length() >= 2) {
            char first = rest.charAt(0);
            char last = rest.charAt(rest.length() - 1);
            if ((first == '`' && last == '`') || (first == '"' && last == '"')
                    || (first == '\'' && last == '\'')) {
                rest = rest.substring(1, rest.length() - 1).trim();
            }
        }
        return rest.isEmpty() ? null : rest;
    }

    private static String preview(String statement) {
        String oneLine = statement.replaceAll("\\s+", " ").trim();
        return oneLine.length() <= STATEMENT_PREVIEW_LENGTH
                ? oneLine : oneLine.substring(0, STATEMENT_PREVIEW_LENGTH) + "…";
    }
}
