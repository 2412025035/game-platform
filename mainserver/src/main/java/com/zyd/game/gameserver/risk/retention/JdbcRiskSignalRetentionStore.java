package com.zyd.game.gameserver.risk.retention;

import java.util.Objects;

import com.zyd.game.jdbc.SqlExecutor;

/**
 * {@link RiskSignalRetentionStore} 的 MySQL 实现。
 *
 * <h2>删除语句为什么带 {@code ServerTsMs <= ?}</h2>
 * 调用方已经筛过一遍，这里再判一次不是重复劳动：统计与删除之间隔着操作者的确认，
 * 这期间可能有新行写入。条件写在 SQL 里，「只删确实已过保留期」就由数据库保证。
 *
 * <h2>为什么按批删除</h2>
 * 一次删几百万行会长时间持有行锁并产生大量 undo，期间采集写入也会被拖慢。
 * 按批把锁范围压到一批之内；工具本身循环到删完。
 *
 * <h2>走哪个索引</h2>
 * 条件只有 {@code ServerTsMs}，对应 {@code Idx_ServerTs}，与按玩家查询无关。
 *
 * <p><b>并发</b>：{@link SqlExecutor} 无状态，本类无状态，可跨线程共享。
 */
public final class JdbcRiskSignalRetentionStore implements RiskSignalRetentionStore {

    /** 明细表名（玩家分片 {@code user_z<originZoneId>} 内）。 */
    public static final String TABLE = "risk_signal_log";

    private final SqlExecutor jdbc;

    private final String table;

    /**
     * @param jdbc 某个玩家分片的数据层（清理要逐库跑）
     */
    public JdbcRiskSignalRetentionStore(SqlExecutor jdbc) {
        this(jdbc, TABLE);
    }

    JdbcRiskSignalRetentionStore(SqlExecutor jdbc, String table) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc 不能为 null（连接由组合根给，本模块不建池）");
        this.table = Objects.requireNonNull(table, "table");
    }

    @Override
    public long countEligible(long cutoffMs) {
        return jdbc.queryLong("SELECT COUNT(*) FROM " + table + " WHERE ServerTsMs <= ?", cutoffMs)
                .orElse(0L);
    }

    @Override
    public int deleteEligibleBatch(long cutoffMs, int limit) {
        return jdbc.update("DELETE FROM " + table + " WHERE ServerTsMs <= ? LIMIT ?", cutoffMs, limit);
    }
}
