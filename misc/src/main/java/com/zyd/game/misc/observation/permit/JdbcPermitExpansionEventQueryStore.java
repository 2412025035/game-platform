package com.zyd.game.misc.observation.permit;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import com.zyd.game.jdbc.SqlExecutor;

/**
 * {@link PermitExpansionEventQueryStore} 的 MySQL 实现（只读，表
 * {@code platform_gm.actor_permit_expansion_log}）。
 *
 * <p><b>按 {@code OccurredAtMs} 倒序</b>：GM 打开页面想先看「最近扩过什么」。
 * 排序键与 {@code Idx_Time} / {@code Idx_Module_Time} 的第一个可比较列对齐，
 * 避免每次翻页都全表扫。
 *
 * <p><b>多取一行判「还有下一页」</b>，不跑 {@code COUNT}：扩容事件本就稀疏，
 * 一次 COUNT 的往返比多取一行贵得多。
 *
 * <p><b>并发</b>：{@link SqlExecutor} 每次调用自借连接，本类无状态。
 */
public final class JdbcPermitExpansionEventQueryStore implements PermitExpansionEventQueryStore {

    private static final String COLUMNS =
            "OccurredAtMs, NodeId, Module, Profile, FromPermit, ToPermit, DeniedInWindow, MaxPermits";

    private static final String SQL_FIND_ALL =
            "SELECT " + COLUMNS + " FROM actor_permit_expansion_log"
                    + " WHERE OccurredAtMs BETWEEN ? AND ?"
                    + " ORDER BY OccurredAtMs DESC, Id DESC LIMIT ? OFFSET ?";

    private static final String SQL_FIND_BY_MODULE =
            "SELECT " + COLUMNS + " FROM actor_permit_expansion_log"
                    + " WHERE Module = ? AND OccurredAtMs BETWEEN ? AND ?"
                    + " ORDER BY OccurredAtMs DESC, Id DESC LIMIT ? OFFSET ?";

    private final SqlExecutor jdbc;

    public JdbcPermitExpansionEventQueryStore(SqlExecutor jdbc) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc 不能为 null");
    }

    /**
     * 查询一页。返回的行数<b>最多为 {@code query.limit()}</b>（多取的那一行只用于判「还有下一页」，
     * 由 {@link #hasMore} 消费）。
     */
    @Override
    public List<PermitExpansionEvent> find(PermitExpansionEventQuery query) {
        Objects.requireNonNull(query, "query 不能为 null");
        List<PermitExpansionEvent> rows = query.module() == null
                ? jdbc.query(SQL_FIND_ALL, JdbcPermitExpansionEventQueryStore::mapRow,
                        query.fromMs(), query.toMs(), query.fetchLimit(), query.offset())
                : jdbc.query(SQL_FIND_BY_MODULE, JdbcPermitExpansionEventQueryStore::mapRow,
                        query.module(), query.fromMs(), query.toMs(), query.fetchLimit(), query.offset());
        if (rows.size() <= query.limit()) {
            return rows;
        }
        List<PermitExpansionEvent> page = new ArrayList<>(rows.subList(0, query.limit()));
        return page;
    }

    /**
     * 是否还有下一页。用「单独再查一次」而不是把标志塞进 {@code find} 的返回：
     * 后者会让接口在「行列表」之外多一个状态，而那个状态对「导出全部」之类的调用方没有意义。
     * 代价是多一条只取 1 行的查询，可接受（这条链路是人工翻页）。
     */
    @Override
    public boolean hasMore(PermitExpansionEventQuery query) {
        Objects.requireNonNull(query, "query 不能为 null");
        PermitExpansionEventQuery probe = PermitExpansionEventQuery.of(
                query.module(), query.fromMs(), query.toMs(), 1, query.offset() + query.limit());
        return !find(probe).isEmpty();
    }

    private static PermitExpansionEvent mapRow(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new PermitExpansionEvent(
                rs.getLong(1),
                rs.getString(2),
                rs.getString(3),
                rs.getString(4),
                rs.getInt(5),
                rs.getInt(6),
                rs.getLong(7),
                rs.getInt(8)
        );
    }
}
