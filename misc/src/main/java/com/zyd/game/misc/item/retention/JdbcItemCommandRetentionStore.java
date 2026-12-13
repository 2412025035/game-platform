package com.zyd.game.misc.item.retention;

import java.util.List;
import java.util.Objects;

import com.zyd.game.jdbc.SqlExecutor;

/**
 * {@link ItemCommandRetentionStore} 的 MySQL 实现。
 *
 * <h2>删除语句为什么都带 {@code CreatedAtMs <= ?}</h2>
 * 调用方已经筛过一遍，这里再判一次不是重复劳动：归档模式下「读一批 → 写归档文件 → 按 id 删」
 * 中间隔着一次磁盘 I/O，这期间行可能被别处改动。条件写在 SQL 里，
 * 「只删确实已过保留期」就由数据库保证，不依赖调用方的时序假设。
 *
 * <h2>批量删除用 {@code LIMIT}，不用「一次删光」</h2>
 * 一次删几万行会长时间持有行锁与大量 undo，期间玩家登录、GM 发奖都可能被拖住。
 * 按批删除把锁范围压到一批之内；工具本身会循环到删完。
 *
 * <p><b>并发</b>：{@link SqlExecutor} 无状态，本类无状态，可跨线程共享。
 */
public final class JdbcItemCommandRetentionStore implements ItemCommandRetentionStore {

    private final SqlExecutor jdbc;

    /**
     * @param jdbc 某个玩家分片（{@code user_z<originZoneId>}）的数据层：清理要逐库跑
     */
    public JdbcItemCommandRetentionStore(SqlExecutor jdbc) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc 不能为 null（连接由组合根给，本模块不建池）");
    }

    @Override
    public long countEligible(long cutoffMs, Long userId) {
        String sql = "SELECT COUNT(*) AS Total FROM user_item_command WHERE CreatedAtMs <= ?"
                + (userId == null ? "" : " AND UserId = ?");
        List<Long> rows = userId == null
                ? jdbc.query(sql, rs -> rs.getLong("Total"), cutoffMs)
                : jdbc.query(sql, rs -> rs.getLong("Total"), cutoffMs, userId);
        return rows.isEmpty() ? 0L : rows.get(0);
    }

    @Override
    public List<Row> scanEligible(long cutoffMs, Long userId, int limit) {
        String sql = "SELECT CommandId, UserId, PayloadDigest, Result, CreatedAtMs"
                + " FROM user_item_command WHERE CreatedAtMs <= ?"
                + (userId == null ? "" : " AND UserId = ?")
                + " ORDER BY CreatedAtMs, CommandId LIMIT ?";
        if (userId == null) {
            return jdbc.query(sql, JdbcItemCommandRetentionStore::map, cutoffMs, limit);
        }
        return jdbc.query(sql, JdbcItemCommandRetentionStore::map, cutoffMs, userId, limit);
    }

    @Override
    public int deleteEligibleByCommandIds(long cutoffMs, List<String> commandIds) {
        if (commandIds == null || commandIds.isEmpty()) {
            return 0;
        }
        StringBuilder sql = new StringBuilder("DELETE FROM user_item_command WHERE CommandId IN (");
        for (int i = 0; i < commandIds.size(); i++) {
            if (i > 0) {
                sql.append(',');
            }
            sql.append('?');
        }
        sql.append(") AND CreatedAtMs <= ?");
        Object[] args = new Object[commandIds.size() + 1];
        for (int i = 0; i < commandIds.size(); i++) {
            args[i] = commandIds.get(i);
        }
        args[commandIds.size()] = cutoffMs;
        return jdbc.update(sql.toString(), args);
    }

    @Override
    public int deleteEligibleBatch(long cutoffMs, Long userId, int limit) {
        String sql = "DELETE FROM user_item_command WHERE CreatedAtMs <= ?"
                + (userId == null ? "" : " AND UserId = ?")
                + " LIMIT ?";
        if (userId == null) {
            return jdbc.update(sql, cutoffMs, limit);
        }
        return jdbc.update(sql, cutoffMs, userId, limit);
    }

    private static Row map(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new Row(rs.getString("CommandId"), rs.getLong("UserId"),
                rs.getString("PayloadDigest"), rs.getString("Result"), rs.getLong("CreatedAtMs"));
    }
}
