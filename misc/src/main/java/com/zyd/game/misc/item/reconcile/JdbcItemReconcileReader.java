package com.zyd.game.misc.item.reconcile;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import com.zyd.game.jdbc.Jdbc;
import com.zyd.game.misc.item.reconcile.ReconcileRecords.GmCommand;
import com.zyd.game.misc.item.reconcile.ReconcileRecords.LedgerSummary;
import com.zyd.game.misc.item.reconcile.ReconcileRecords.ServerCommand;

/**
 * <b>只读对账读取器</b>：分别从 GM 库与游戏服物品库查询时间窗口内的命令快照。
 *
 * <p><b>为什么按 {@code UpdatedAtMs} 切时间窗</b>：一条较早受理（{@code CreatedAtMs} 在窗口之前）
 * 但在崩溃前后被重试派发并标成 {@code COMMITTED}/{@code UNKNOWN} 的命令，其 {@code UpdatedAtMs}
 * 落在崩溃窗口内；按 {@code CreatedAtMs} 查会把它漏掉。
 *
 * <p><b>为什么对游戏服表分批 {@code IN (...)} 查询</b>：按单批 {@value #IN_BATCH_SIZE} 个 id 切块，
 * 避免一次扫全表，同时避开 MySQL 的 {@code max_allowed_packet} 与超长占位符列表风险。
 *
 * <p><b>硬边界</b>：本类只有 {@code SELECT} 语句，绝不修改任何表。
 * <b>并发</b>：持有无状态 {@link Jdbc}，本类无状态，可安全跨线程共享。
 */
public final class JdbcItemReconcileReader {

    /** 单次 {@code IN (...)} 查询的命令 id 上限。 */
    static final int IN_BATCH_SIZE = 500;

    private static final String SQL_GM_WINDOW =
            "SELECT CommandId, Operator, UserId, Reason, ItemsText, PayloadDigest, Status,"
                    + " ResultCode, AttemptCount, CreatedAtMs, UpdatedAtMs, FinishedAtMs"
                    + " FROM gm_item_command"
                    + " WHERE UpdatedAtMs >= ? AND UpdatedAtMs <= ?"
                    + " ORDER BY UpdatedAtMs ASC, CommandId ASC";

    private static final String SQL_SERVER_COMMANDS_HEAD =
            "SELECT CommandId, UserId, PayloadDigest, Result, CreatedAtMs"
                    + " FROM user_item_command WHERE CommandId IN (";

    private static final String SQL_LEDGER_HEAD =
            "SELECT CommandId, UserId, PayloadDigest"
                    + " FROM user_item_ledger WHERE CommandId IN (";

    private final Jdbc gmJdbc;
    private final Jdbc itemJdbc;

    public JdbcItemReconcileReader(Jdbc gmJdbc, Jdbc itemJdbc) {
        this.gmJdbc = Objects.requireNonNull(gmJdbc, "gmJdbc 不能为 null");
        this.itemJdbc = Objects.requireNonNull(itemJdbc, "itemJdbc 不能为 null");
    }

    /**
     * 读取时间窗（闭区间 {@code [sinceMs, untilMs]}）内的 GM 命令，并去游戏服库核查对应落库痕迹。
     *
     * @param sinceMs 起始毫秒时间戳（含）
     * @param untilMs 截止毫秒时间戳（含，不得小于 {@code sinceMs}）
     * @return 对账报告
     */
    public ItemReconciler.Report readAndReconcile(long sinceMs, long untilMs) {
        if (untilMs < sinceMs) {
            throw new IllegalArgumentException("untilMs 不能小于 sinceMs：sinceMs=" + sinceMs
                    + " untilMs=" + untilMs);
        }
        List<GmCommand> gmCommands = readGmCommands(sinceMs, untilMs);
        if (gmCommands.isEmpty()) {
            return ItemReconciler.reconcile(gmCommands, Collections.emptyMap(), Collections.emptyMap());
        }
        List<String> commandIds = new ArrayList<>(gmCommands.size());
        for (GmCommand command : gmCommands) {
            commandIds.add(command.commandId());
        }
        Map<String, ServerCommand> serverCommands = readServerCommands(commandIds);
        Map<String, LedgerSummary> ledgers = readLedgers(commandIds);
        return ItemReconciler.reconcile(gmCommands, serverCommands, ledgers);
    }

    List<GmCommand> readGmCommands(long sinceMs, long untilMs) {
        return gmJdbc.query(SQL_GM_WINDOW, rs -> {
            long finishedRaw = rs.getLong("FinishedAtMs");
            Long finishedAtMs = rs.wasNull() ? null : finishedRaw;
            return new GmCommand(
                    rs.getString("CommandId"),
                    rs.getString("Operator"),
                    rs.getLong("UserId"),
                    rs.getString("Reason"),
                    rs.getString("ItemsText"),
                    rs.getString("PayloadDigest"),
                    rs.getString("Status"),
                    rs.getString("ResultCode"),
                    rs.getInt("AttemptCount"),
                    rs.getLong("CreatedAtMs"),
                    rs.getLong("UpdatedAtMs"),
                    finishedAtMs);
        }, sinceMs, untilMs);
    }

    Map<String, ServerCommand> readServerCommands(List<String> commandIds) {
        Map<String, ServerCommand> result = new LinkedHashMap<>();
        for (int start = 0; start < commandIds.size(); start += IN_BATCH_SIZE) {
            List<String> chunk = commandIds.subList(start, Math.min(start + IN_BATCH_SIZE, commandIds.size()));
            String sql = SQL_SERVER_COMMANDS_HEAD + placeholders(chunk.size()) + ")";
            List<ServerCommand> rows = itemJdbc.query(sql, rs -> new ServerCommand(
                    rs.getString("CommandId"),
                    rs.getLong("UserId"),
                    rs.getString("PayloadDigest"),
                    rs.getString("Result"),
                    rs.getLong("CreatedAtMs")),
                    chunk.toArray());
            for (ServerCommand row : rows) {
                result.put(row.commandId(), row);
            }
        }
        return result;
    }

    Map<String, LedgerSummary> readLedgers(List<String> commandIds) {
        Map<String, LedgerAccumulator> accumulators = new LinkedHashMap<>();
        for (int start = 0; start < commandIds.size(); start += IN_BATCH_SIZE) {
            List<String> chunk = commandIds.subList(start, Math.min(start + IN_BATCH_SIZE, commandIds.size()));
            String sql = SQL_LEDGER_HEAD + placeholders(chunk.size()) + ")";
            List<LedgerRow> rows = itemJdbc.query(sql, rs -> new LedgerRow(
                    rs.getString("CommandId"),
                    rs.getLong("UserId"),
                    rs.getString("PayloadDigest")),
                    chunk.toArray());
            for (LedgerRow row : rows) {
                LedgerAccumulator acc = accumulators.computeIfAbsent(row.commandId(), k -> new LedgerAccumulator());
                acc.rowCount++;
                acc.userIds.add(row.userId());
                acc.payloadDigests.add(row.payloadDigest());
            }
        }
        Map<String, LedgerSummary> result = new LinkedHashMap<>(accumulators.size());
        for (Map.Entry<String, LedgerAccumulator> entry : accumulators.entrySet()) {
            LedgerAccumulator acc = entry.getValue();
            result.put(entry.getKey(), new LedgerSummary(
                    entry.getKey(), acc.rowCount, acc.userIds, acc.payloadDigests));
        }
        return result;
    }

    private static String placeholders(int count) {
        StringBuilder sb = new StringBuilder(count * 3);
        for (int i = 0; i < count; i++) {
            if (i > 0) {
                sb.append(", ");
            }
            sb.append('?');
        }
        return sb.toString();
    }

    private record LedgerRow(String commandId, long userId, String payloadDigest) {
    }

    private static final class LedgerAccumulator {
        int rowCount;
        final Set<Long> userIds = new LinkedHashSet<>();
        final Set<String> payloadDigests = new LinkedHashSet<>();
    }
}
