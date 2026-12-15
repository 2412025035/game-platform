package com.zyd.game.paymentserver.order;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;

import com.zyd.game.jdbc.Jdbc;
import com.zyd.game.jdbc.RowMapper;

/**
 * {@code pay_order} 的 JDBC 实现（写库 {@code platform_pay}）。
 *
 * <p><b>所有状态迁移都是条件 UPDATE（CAS）</b>：不读后写。影响行数为 0 = 别人已经推进过，
 * 本 worker 放弃这次尝试。这是「两个 worker 同时处理同一订单」的唯一防线
 * （{@code pay_order} 上没有行锁服务）。
 *
 * <p><b>落账用 INSERT + 撞唯一键回读</b>：并发重复推送时两条都会走 INSERT，
 * 只有一条成功；失败的那条回读已有行并比对内容，决定 {@code DUPLICATE} 还是 {@code CONFLICT}。
 */
public final class JdbcPayOrderStore implements PayOrderStore {

    private static final RowMapper<Loaded> LOADED = JdbcPayOrderStore::mapLoaded;

    private final Jdbc jdbc;

    public JdbcPayOrderStore(Jdbc jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public InsertResult insertIfAbsent(PayOrder order, Long paidTimeMs, long nowMs) {
        int inserted;
        try {
            inserted = jdbc.update("""
                    INSERT INTO pay_order
                      (OrderId, ThirdOrderId, UserId, ZoneId, ProductId, AmountCent, Channel, DeliverVia,
                       ItemsText, PayloadDigest, State, DeliverCommandId, PaidTimeMs, CreatedAtMs, UpdatedAtMs)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    order.orderId(), order.thirdOrderId(), order.userId(), order.zoneId(), order.productId(),
                    order.amountCent(), order.channel(), order.deliverVia(), order.itemsText(),
                    order.payloadDigest(), PayOrderState.CREATED.name(), order.deliverCommandId(),
                    paidTimeMs, nowMs, nowMs);
        } catch (com.zyd.game.jdbc.DataAccessException e) {
            // 唯一键冲突（OrderId 主键或 ThirdOrderId 唯一键）：并发重复推送，回读比对。
            if (!isDuplicateKey(e)) {
                throw e;
            }
            inserted = 0;
        }
        if (inserted == 1) {
            return InsertResult.INSERTED;
        }
        Optional<Loaded> existing = find(order.orderId());
        if (existing.isEmpty()) {
            existing = order.thirdOrderId() == null ? Optional.empty() : findByThirdOrderId(order.thirdOrderId());
        }
        Loaded row = existing.orElseThrow(() -> new IllegalStateException(
                "插入撞唯一键后回读不到订单：" + order.orderId() + "；说明并发写入尚未可见或键不是这两列"));
        boolean same = row.amountCent() == order.amountCent()
                && row.payloadDigest().equals(order.payloadDigest())
                && row.userId() == order.userId()
                && row.itemsText().equals(order.itemsText())
                && java.util.Objects.equals(row.thirdOrderId(), order.thirdOrderId());
        return same ? InsertResult.DUPLICATE : InsertResult.CONFLICT;
    }

    @Override
    public Optional<Loaded> find(String orderId) {
        return jdbc.queryOne("SELECT * FROM pay_order WHERE OrderId = ?", LOADED, orderId);
    }

    @Override
    public Optional<Loaded> findByThirdOrderId(String thirdOrderId) {
        return jdbc.queryOne("SELECT * FROM pay_order WHERE ThirdOrderId = ?", LOADED, thirdOrderId);
    }

    @Override
    public void markChannelAcked(String orderId, long nowMs) {
        jdbc.update("UPDATE pay_order SET ChannelAckAtMs = ?, UpdatedAtMs = ? "
                + "WHERE OrderId = ? AND ChannelAckAtMs IS NULL", nowMs, nowMs, orderId);
    }

    @Override
    public boolean claimForDelivery(String orderId, long nowMs) {
        return jdbc.update("""
                UPDATE pay_order
                   SET State = ?, LastRetryTimeMs = ?, RetryCount = RetryCount + 1, UpdatedAtMs = ?
                 WHERE OrderId = ? AND State IN (?, ?)
                """, PayOrderState.DELIVERING.name(), nowMs, nowMs, orderId,
                PayOrderState.CREATED.name(), PayOrderState.UNKNOWN.name()) == 1;
    }

    @Override
    public boolean markDelivered(String orderId, String resultCode, long nowMs) {
        return jdbc.update("""
                UPDATE pay_order
                   SET State = ?, DeliverTimeMs = ?, ResultCode = ?, ResultDetail = '', UpdatedAtMs = ?
                 WHERE OrderId = ? AND State = ?
                """, PayOrderState.DELIVERED.name(), nowMs, resultCode, nowMs, orderId,
                PayOrderState.DELIVERING.name()) == 1;
    }

    @Override
    public boolean markRejected(String orderId, String resultCode, String detail, long nowMs) {
        return jdbc.update("""
                UPDATE pay_order
                   SET State = ?, ResultCode = ?, ResultDetail = ?, UpdatedAtMs = ?
                 WHERE OrderId = ? AND State = ?
                """, PayOrderState.REJECTED.name(), resultCode, truncate(detail), nowMs, orderId,
                PayOrderState.DELIVERING.name()) == 1;
    }

    @Override
    public boolean markUnknown(String orderId, String resultCode, String detail, long nowMs) {
        return jdbc.update("""
                UPDATE pay_order
                   SET State = ?, ResultCode = ?, ResultDetail = ?, UpdatedAtMs = ?
                 WHERE OrderId = ? AND State = ?
                """, PayOrderState.UNKNOWN.name(), resultCode, truncate(detail), nowMs, orderId,
                PayOrderState.DELIVERING.name()) == 1;
    }

    @Override
    public List<Loaded> findDue(PayOrderState state, long dueBeforeMs, int limit) {
        return jdbc.query("""
                SELECT * FROM pay_order
                 WHERE State = ? AND (LastRetryTimeMs IS NULL OR LastRetryTimeMs <= ?)
                 ORDER BY LastRetryTimeMs ASC
                 LIMIT ?
                """, LOADED, state.name(), dueBeforeMs, limit);
    }

    @Override
    public long countByState(PayOrderState state) {
        // COUNT(*) 永远有一行，所以 queryLong 一定非空；空表时是 0。
        return jdbc.queryLong("SELECT COUNT(*) FROM pay_order WHERE State = ?", state.name()).orElse(0L);
    }

    private static Loaded mapLoaded(ResultSet rs) throws SQLException {
        return new Loaded(rs.getString("OrderId"), rs.getString("ThirdOrderId"), rs.getLong("UserId"),
                rs.getInt("ZoneId"), rs.getString("ProductId"), rs.getLong("AmountCent"),
                rs.getString("Channel"), rs.getString("DeliverVia"), rs.getString("ItemsText"),
                rs.getString("PayloadDigest"), rs.getString("DeliverCommandId"),
                PayOrderState.valueOf(rs.getString("State")), rs.getInt("RetryCount"),
                nullableLong(rs, "LastRetryTimeMs"), rs.getString("ResultCode"),
                rs.getString("ResultDetail"), nullableLong(rs, "ChannelAckAtMs"),
                rs.getLong("CreatedAtMs"));
    }

    private static Long nullableLong(ResultSet rs, String column) throws SQLException {
        long value = rs.getLong(column);
        return rs.wasNull() ? null : value;
    }

    private static String truncate(String detail) {
        if (detail == null) {
            return "";
        }
        return detail.length() <= 512 ? detail : detail.substring(0, 512);
    }

    /** 唯一键冲突：SQLState 23000 / 错误码 1062（MySQL 与 MariaDB 一致）。 */
    private static boolean isDuplicateKey(com.zyd.game.jdbc.DataAccessException e) {
        Throwable cause = e.getCause();
        while (cause != null) {
            if (cause instanceof SQLException sql) {
                return "23000".equals(sql.getSQLState()) || sql.getErrorCode() == 1062;
            }
            cause = cause.getCause();
        }
        String message = e.getMessage();
        return message != null && (message.contains("Duplicate entry") || message.contains("1062"));
    }
}
