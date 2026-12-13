package com.zyd.game.misc.mail.broadcast;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

import com.zyd.game.jdbc.SqlExecutor;

/** {@code user_z*.mail_broadcast_state} 的 JDBC 实现。 */
public final class JdbcBroadcastStateStore implements BroadcastStateStore {

    private static final String COLUMNS =
            "UserId, BroadcastId, ReadAtMs, ClaimedAtMs, ClaimCommandId";

    private final SqlExecutor jdbc;

    public JdbcBroadcastStateStore(SqlExecutor jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public List<BroadcastState> findAll(long userId, Collection<Long> broadcastIds) {
        if (broadcastIds == null || broadcastIds.isEmpty()) {
            return List.of();
        }
        List<BroadcastState> result = new ArrayList<>();
        for (Long id : broadcastIds) {
            find(userId, id).ifPresent(result::add);
        }
        return result;
    }

    @Override
    public Optional<BroadcastState> find(long userId, long broadcastId) {
        return jdbc.queryOne("SELECT " + COLUMNS + " FROM mail_broadcast_state"
                + " WHERE UserId=? AND BroadcastId=?", this::map, userId, broadcastId);
    }

    @Override
    public boolean markRead(long userId, long broadcastId, long nowMs) {
        // 先尝试更新已有行；没有行时插入。重复 read 由 COALESCE 保留首次时间。
        int updated = jdbc.update("UPDATE mail_broadcast_state SET ReadAtMs=COALESCE(ReadAtMs,?)"
                + " WHERE UserId=? AND BroadcastId=?", nowMs, userId, broadcastId);
        if (updated > 0) {
            return true;
        }
        return jdbc.update("INSERT INTO mail_broadcast_state(UserId, BroadcastId, ReadAtMs)"
                + " VALUES(?,?,?) ON DUPLICATE KEY UPDATE ReadAtMs=COALESCE(ReadAtMs,VALUES(ReadAtMs))",
                userId, broadcastId, nowMs) > 0;
    }

    @Override
    public boolean claim(long userId, long broadcastId, long nowMs, String claimCommandId) {
        int updated = jdbc.update("UPDATE mail_broadcast_state SET ClaimedAtMs=?, ClaimCommandId=?"
                + " WHERE UserId=? AND BroadcastId=? AND ClaimedAtMs IS NULL",
                nowMs, claimCommandId, userId, broadcastId);
        if (updated > 0) {
            return true;
        }
        // 崩溃发生在发放后、状态插入前：补插状态。若别人已领则不会命中。
        return jdbc.update("INSERT INTO mail_broadcast_state(UserId, BroadcastId, ClaimedAtMs, ClaimCommandId)"
                + " VALUES(?,?,?,?) ON DUPLICATE KEY UPDATE ClaimedAtMs=IF(ClaimedAtMs IS NULL, VALUES(ClaimedAtMs), ClaimedAtMs),"
                + " ClaimCommandId=COALESCE(ClaimCommandId, VALUES(ClaimCommandId))",
                userId, broadcastId, nowMs, claimCommandId) > 0;
    }

    private BroadcastState map(ResultSet rs) throws SQLException {
        return new BroadcastState(rs.getLong("UserId"), rs.getLong("BroadcastId"),
                nullableLong(rs, "ReadAtMs"), nullableLong(rs, "ClaimedAtMs"),
                rs.getString("ClaimCommandId"));
    }

    private static Long nullableLong(ResultSet rs, String column) throws SQLException {
        long value = rs.getLong(column);
        return rs.wasNull() ? null : value;
    }
}
