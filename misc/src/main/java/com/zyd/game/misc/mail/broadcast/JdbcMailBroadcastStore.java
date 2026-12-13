package com.zyd.game.misc.mail.broadcast;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import com.zyd.game.jdbc.Jdbc;
import com.zyd.game.jdbc.SqlExecutor;
import com.zyd.game.jdbc.Tx;
import com.zyd.game.misc.mail.MailAttachments;
import com.zyd.game.misc.mail.MailType;

/** MySQL 广播模板仓储；创建走显式事务，读与停止均为单条 SQL。 */
public final class JdbcMailBroadcastStore implements MailBroadcastStore {

    private static final String COLUMNS =
            "BroadcastId, Operator, IdempotencyKey, PayloadDigest, ScopeType, ScopeId, IncludeFuture,"
                    + " MailType, Title, Body, Attachments, Reason, CreatedAtMs, ExpireAtMs, Status,"
                    + " TerminatedAtMs";

    private static final String SQL_FIND_IDEMPOTENCY =
            "SELECT " + COLUMNS + " FROM mail_broadcast WHERE Operator=? AND IdempotencyKey=?";

    private static final String SQL_FIND_ID =
            "SELECT " + COLUMNS + " FROM mail_broadcast WHERE BroadcastId=?";

    private static final String SQL_ZONES =
            "SELECT OriginZoneId FROM mail_broadcast_zone WHERE BroadcastId=? ORDER BY OriginZoneId";

    private static final String SQL_INSERT =
            "INSERT INTO mail_broadcast(BroadcastId, Operator, IdempotencyKey, PayloadDigest, ScopeType,"
                    + " ScopeId, IncludeFuture, MailType, Title, Body, Attachments, Reason, CreatedAtMs,"
                    + " ExpireAtMs, Status) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,'ACTIVE')";

    private static final String SQL_INSERT_ZONE =
            "INSERT INTO mail_broadcast_zone(BroadcastId, OriginZoneId) VALUES(?,?)";

    private static final String SQL_TERMINATE =
            "UPDATE mail_broadcast SET Status='TERMINATED', TerminatedAtMs=?"
                    + " WHERE BroadcastId=? AND Status='ACTIVE'";

    private static final String SQL_LIST_FOR_ZONE =
            "SELECT " + prefixedColumns("b.")
                    + " FROM mail_broadcast b"
                    + " WHERE b.ExpireAtMs > ? AND (b.ScopeType='ALL' OR EXISTS ("
                    + " SELECT 1 FROM mail_broadcast_zone z WHERE z.BroadcastId=b.BroadcastId"
                    + " AND z.OriginZoneId=?))"
                    + " ORDER BY b.CreatedAtMs DESC, b.BroadcastId DESC LIMIT ?";

    private static String prefixedColumns(String prefix) {
        StringBuilder sql = new StringBuilder();
        for (String column : COLUMNS.split(", ")) {
            if (!sql.isEmpty()) {
                sql.append(", ");
            }
            sql.append(prefix).append(column);
        }
        return sql.toString();
    }

    private final SqlExecutor jdbc;

    public JdbcMailBroadcastStore(SqlExecutor jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Optional<MailBroadcast> findByIdempotencyKey(String operator, String idempotencyKey) {
        return jdbc.queryOne(SQL_FIND_IDEMPOTENCY, this::map, operator, idempotencyKey)
                .map(this::withZones);
    }

    @Override
    public Optional<MailBroadcast> find(long broadcastId) {
        return jdbc.queryOne(SQL_FIND_ID, this::map, broadcastId).map(this::withZones);
    }

    @Override
    public void insert(long broadcastId, String operator, MailBroadcastDraft draft) {
        if (jdbc instanceof Jdbc transactional) {
            transactional.inTransaction(tx -> {
                insert(tx, broadcastId, operator, draft);
                return null;
            });
            return;
        }
        // GM 组合根使用 Jdbc；其他 SqlExecutor 实现没有共同事务接口，不能假装模板与范围能原子写入。
        throw new IllegalStateException("广播创建需要 Jdbc 事务实现，实际：" + jdbc.getClass().getName());
    }

    private void insert(Tx tx, long id, String operator, MailBroadcastDraft d) {
        tx.update(SQL_INSERT, id, operator, d.idempotencyKey(), d.payloadDigest(), d.scopeType().name(),
                d.scopeId(), d.includeFuture() ? 1 : 0, d.type().name(), d.title(), d.body(),
                MailAttachments.format(d.attachments()), d.reason(), d.createdAtMs(), d.expireAtMs());
        if (d.scopeType() != MailBroadcastScope.ALL) {
            for (Integer zone : d.originZoneIds()) {
                tx.update(SQL_INSERT_ZONE, id, zone);
            }
        }
    }

    @Override
    public boolean terminate(long broadcastId, long nowMs) {
        return jdbc.update(SQL_TERMINATE, nowMs, broadcastId) > 0;
    }

    @Override
    public List<MailBroadcast> listForOriginZone(int originZoneId, long nowMs, int limit) {
        int effective = limit <= 0 ? 50 : Math.min(limit, 200);
        List<MailBroadcast> rows = jdbc.query(SQL_LIST_FOR_ZONE, this::map, nowMs, originZoneId, effective);
        // LEFT JOIN 可能让一个 UNIT 模板因多个区重复出现；按 id 去重并补齐范围。
        Map<Long, MailBroadcast> unique = new LinkedHashMap<>();
        for (MailBroadcast row : rows) {
            unique.putIfAbsent(row.broadcastId(), row);
        }
        List<MailBroadcast> result = new ArrayList<>(unique.size());
        for (MailBroadcast row : unique.values()) {
            result.add(row.scopeType() == MailBroadcastScope.ALL ? row : withZones(row));
        }
        return result;
    }

    private MailBroadcast withZones(MailBroadcast row) {
        if (row.scopeType() == MailBroadcastScope.ALL) {
            return row;
        }
        List<Integer> zones = jdbc.query(SQL_ZONES, rs -> rs.getInt(1), row.broadcastId());
        return new MailBroadcast(row.broadcastId(), row.operator(), row.idempotencyKey(),
                row.payloadDigest(), row.scopeType(), row.scopeId(), row.includeFuture(), row.type(),
                row.title(), row.body(), row.attachments(), row.reason(), row.createdAtMs(),
                row.expireAtMs(), row.terminated(), row.terminatedAtMs(), zones);
    }

    private MailBroadcast map(ResultSet rs) throws SQLException {
        long id = rs.getLong("BroadcastId");
        return new MailBroadcast(id, rs.getString("Operator"), rs.getString("IdempotencyKey"),
                rs.getString("PayloadDigest"), MailBroadcastScope.valueOf(rs.getString("ScopeType")),
                nullableLong(rs, "ScopeId"), rs.getInt("IncludeFuture") != 0,
                MailType.valueOf(rs.getString("MailType")), rs.getString("Title"), rs.getString("Body"),
                MailAttachments.parse(rs.getString("Attachments")), rs.getString("Reason"),
                rs.getLong("CreatedAtMs"), rs.getLong("ExpireAtMs"),
                "TERMINATED".equals(rs.getString("Status")), nullableLong(rs, "TerminatedAtMs"), List.of());
    }

    private static Long nullableLong(ResultSet rs, String column) throws SQLException {
        long value = rs.getLong(column);
        return rs.wasNull() ? null : value;
    }
}
