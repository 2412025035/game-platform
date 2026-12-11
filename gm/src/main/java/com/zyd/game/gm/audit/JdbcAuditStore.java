package com.zyd.game.gm.audit;

import java.util.ArrayList;
import java.util.List;

import com.zyd.game.jdbc.Jdbc;

/**
 * 审计表 {@code gm_audit_log} 的写入实现（单条 INSERT）。
 *
 * <p><b>为什么单条 INSERT 就够</b>：审计是「追加事件」，没有读改写、没有跨行约束。
 * 一次请求一条语句，不持有事务、不占连接等第二次往返 —— 管理端的请求量级很小，
 * 但库可能正忙，少一次往返就少一次拖慢请求的机会。
 *
 * <p><b>为什么不在应用层缓冲后批量写</b>：批量写会把「已经回过 200」与「审计已落盘」
 * 之间的窗口拉长，进程被杀时丢的是整批而不是一条。这个取舍在写操作上线后要重新评估
 * （那时写操作必须先审计后执行），现在读多写少，不值得为吞吐牺牲确定性。
 *
 * <p><b>表结构</b>：{@code game-platform/db/schema/13-platform_gm.schema.sql}。
 * <b>并发</b>：{@link Jdbc} 无状态，本类无状态，可跨线程共享。
 */
public final class JdbcAuditStore implements AuditStore, AuditQueryStore {

    private static final String SQL_INSERT = "INSERT INTO gm_audit_log"
            + "(OccurredAtMs, Operator, Method, Path, Status, Outcome, DurationMs, ClientIp, UserAgent, Detail)"
            + " VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

    private static final String SQL_SELECT_HEAD = "SELECT OccurredAtMs, Operator, Method, Path, Status, Outcome,"
            + " DurationMs, ClientIp, UserAgent, Detail FROM gm_audit_log WHERE OccurredAtMs BETWEEN ? AND ?";

    private final Jdbc jdbc;

    public JdbcAuditStore(Jdbc jdbc) {
        if (jdbc == null) {
            throw new IllegalArgumentException("jdbc 不能为 null（连接池由组合根建，本类不建池）");
        }
        this.jdbc = jdbc;
    }

    @Override
    public void append(AuditEntry entry) {
        if (entry == null) {
            throw new IllegalArgumentException("entry 不能为 null");
        }
        jdbc.update(SQL_INSERT,
                entry.occurredAtMs(),
                entry.operator(),
                entry.method(),
                entry.path(),
                entry.status(),
                entry.outcome().name(),
                entry.durationMs(),
                entry.clientIp(),
                entry.userAgent(),
                entry.detail());
    }

    /**
     * 按条件查询，新的在前。
     *
     * <p><b>为什么不用字符串拼 SQL</b>：{@code operator} 与 {@code outcome} 都来自 HTTP 参数。
     * 条件用 {@link StringBuilder} 拼的是<b>固定的片段</b>，值一律走占位符 ——
     * 这和「把参数拼进 SQL」看起来只差一个 {@code +}，后果却是整张审计表可被读穿。
     *
     * <p><b>为什么多取一行</b>：用来判断「还有没有下一页」，省掉一次 {@code COUNT(*)}；
     * 在只增不改的表上，全表 COUNT 是这个接口里最慢的一条 SQL。多取的那一行在
     * {@link AuditQuery#limit()} 处截掉，不会返回给调用方。
     */
    @Override
    public List<AuditEntry> find(AuditQuery query) {
        if (query == null) {
            throw new IllegalArgumentException("query 不能为 null（用 AuditQuery.of 规范化参数）");
        }
        StringBuilder sql = new StringBuilder(SQL_SELECT_HEAD);
        List<Object> args = new ArrayList<>();
        args.add(query.fromMs());
        args.add(query.toMs());
        if (query.operator() != null) {
            sql.append(" AND Operator = ?");
            args.add(query.operator());
        }
        if (query.outcome() != null) {
            sql.append(" AND Outcome = ?");
            args.add(query.outcome().name());
        }
        sql.append(" ORDER BY Id DESC LIMIT ? OFFSET ?");
        args.add(query.fetchLimit());
        args.add(query.offset());

        List<AuditEntry> rows = jdbc.query(sql.toString(), JdbcAuditStore::map, args.toArray());
        return rows.size() <= query.limit() ? rows : List.copyOf(rows.subList(0, query.limit()));
    }

    private static AuditEntry map(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new AuditEntry(
                rs.getLong("OccurredAtMs"),
                rs.getString("Operator"),
                rs.getString("Method"),
                rs.getString("Path"),
                rs.getInt("Status"),
                AuditOutcome.valueOf(rs.getString("Outcome")),
                rs.getInt("DurationMs"),
                rs.getString("ClientIp"),
                rs.getString("UserAgent"),
                rs.getString("Detail"));
    }
}
