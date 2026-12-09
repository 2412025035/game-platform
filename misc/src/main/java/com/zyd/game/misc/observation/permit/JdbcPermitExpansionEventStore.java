package com.zyd.game.misc.observation.permit;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import com.zyd.game.jdbc.SqlExecutor;

/**
 * {@link PermitExpansionEventStore} 的 MySQL 实现（表见
 * {@code db/schema/13-platform_gm.schema.sql} 的 {@code actor_permit_expansion_log}）。
 *
 * <p><b>单条 INSERT 批量执行</b>而不是一条多值 INSERT：空列表要能直接返回，
 * 而拼多值 INSERT 需要按批大小生成 SQL 字符串 —— 那既让每批一条新 SQL（解析开销），
 * 又让「批大小变了」变成一次 SQL 形状变化。{@link SqlExecutor#batch} 已经是
 * {@code addBatch/executeBatch}，语义相同且没有这些副作用。
 *
 * <p><b>没有显式事务</b>：与仓库既有约定一致（游戏服不做显式事务）。表没有唯一键，
 * 部分成功在库侧不会产生冲突；调用方唯一的补偿是「整批重试」，最坏结果是重复几行。
 *
 * <p><b>并发</b>：{@link SqlExecutor} 每次调用自借连接，本类无状态。
 */
public final class JdbcPermitExpansionEventStore implements PermitExpansionEventStore {

    private static final String SQL_INSERT =
            "INSERT INTO actor_permit_expansion_log"
                    + "(OccurredAtMs, NodeId, Module, Profile, FromPermit, ToPermit, DeniedInWindow, MaxPermits)"
                    + " VALUES(?, ?, ?, ?, ?, ?, ?, ?)";

    private final SqlExecutor jdbc;

    public JdbcPermitExpansionEventStore(SqlExecutor jdbc) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc 不能为 null");
    }

    @Override
    public void insertBatch(List<PermitExpansionEvent> events) {
        if (events == null || events.isEmpty()) {
            return;
        }
        List<Object[]> rows = new ArrayList<>(events.size());
        for (PermitExpansionEvent event : events) {
            Objects.requireNonNull(event, "event 不能为 null");
            rows.add(new Object[] {
                    event.occurredAtMs(),
                    event.nodeId(),
                    event.module(),
                    event.profile(),
                    event.fromPermit(),
                    event.toPermit(),
                    event.deniedInWindow(),
                    event.maxPermits()
            });
        }
        jdbc.batch(SQL_INSERT, rows);
    }

    /** 表名（建表脚本里的真名；用于写模式守卫与日志）。 */
    public static final String TABLE = "actor_permit_expansion_log";
}
