package com.zyd.game.gameserver.user.settlement;

import java.util.Optional;

import com.zyd.game.gameserver.db.shard.ShardHandle;
import com.zyd.game.gameserver.db.shard.ShardRouter;
import com.zyd.game.gameserver.db.shard.ShardedStore;
import com.zyd.game.jdbc.DataAccessException;
import com.zyd.game.jdbc.SqlExecutor;

/**
 * <b>结算入账记录的 MySQL 实现</b>：判重（一条 SELECT）+ 记录（一条 INSERT）。
 *
 * <p><b>表结构</b>：{@code game-platform/db/schema/20-user_z.schema.sql} 的 {@code user_settlement}。
 *
 * <p><b>为什么 {@code find} 必须带 {@code userId}</b>：记录按玩家分片，
 * 没有 {@code userId} 就只能广播扫全部库。查询同时带 {@code RoundId} 与 {@code UserId}：
 * 前者是唯一键的一部分，后者是分片边界的兜底。
 *
 * <p><b>并发</b>：无状态；单条语句由数据库串行化，唯一键是最后的防线。
 */
public final class JdbcSettlementRecordStore implements SettlementRecordStore {

    private static final String SQL_SELECT =
            "SELECT RoundId, UserId, RoomId, RoomTypeId, Seat, ScoreDelta, AppliedAtMs FROM user_settlement"
                    + " WHERE UserId = ? AND RoundId = ?";

    private static final String SQL_INSERT =
            "INSERT INTO user_settlement(RoundId, UserId, RoomId, RoomTypeId, Seat, ScoreDelta, AppliedAtMs)"
                    + " VALUES(?, ?, ?, ?, ?, ?, ?)";

    private final ShardRouter router;

    private final ShardedStore<SqlExecutor> shards;

    /**
     * @param router 分片路由（{@code tableName} 应为 {@code user_settlement}）
     */
    public JdbcSettlementRecordStore(ShardRouter router) {
        if (router == null) {
            throw new IllegalArgumentException("router 不能为 null（连接由组合根给，本模块不建池）");
        }
        this.router = router;
        this.shards = new ShardedStore<SqlExecutor>(router, (targetId, executor) -> executor);
    }

    @Override
    public Optional<Record> find(long userId, String roundId) {
        if (roundId == null || roundId.isBlank()) {
            throw new IllegalArgumentException("roundId 不能为空");
        }
        ShardHandle<SqlExecutor> shard = shards.handleOf(userId);
        return shard.store().queryOne(SQL_SELECT,
                rs -> new Record(rs.getString("RoundId"), rs.getLong("UserId"), rs.getString("RoomId"),
                        rs.getString("RoomTypeId"), rs.getInt("Seat"), rs.getLong("ScoreDelta"),
                        rs.getLong("AppliedAtMs")),
                userId, roundId);
    }

    @Override
    public void save(Record record) {
        if (record == null) {
            throw new IllegalArgumentException("record 不能为 null");
        }
        ShardHandle<SqlExecutor> shard = shards.handleOf(record.userId());
        try {
            shard.store().update(SQL_INSERT, record.roundId(), record.userId(), record.roomId(),
                    record.roomTypeId(), record.seat(), record.scoreDelta(), record.appliedAtMs());
        } catch (RuntimeException e) {
            DataAccessException dataAccess = findDataAccess(e);
            if (dataAccess != null && "23000".equals(dataAccess.sqlState())) {
                throw new SettlementRecordConflictException(record.roundId(), record.userId(),
                        "结算记录重复写入：roundId=" + record.roundId() + " userId=" + record.userId()
                                + " target=" + shard.targetId()
                                + "（并发重复已发生，积分可能被加过两次，需要按记录核对）", e);
            }
            throw e;
        }
    }

    /** 在异常链里找底层 {@link DataAccessException}（分片执行器可能包一层）。 */
    private static DataAccessException findDataAccess(Throwable error) {
        Throwable current = error;
        int guard = 8;
        while (current != null && guard-- > 0) {
            if (current instanceof DataAccessException) {
                return (DataAccessException) current;
            }
            current = current.getCause();
        }
        return null;
    }
}
