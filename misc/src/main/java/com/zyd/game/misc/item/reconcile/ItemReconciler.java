package com.zyd.game.misc.item.reconcile;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import com.zyd.game.misc.item.reconcile.ReconcileRecords.GmCommand;
import com.zyd.game.misc.item.reconcile.ReconcileRecords.LedgerSummary;
import com.zyd.game.misc.item.reconcile.ReconcileRecords.ServerCommand;

/**
 * <b>物品崩溃窗口对账的纯计算核心</b>：无 I/O、无数据库依赖，把 GM 侧与游戏服侧快照按规则逐条定性。
 *
 * <p><b>为什么与 JDBC 读取分离</b>：对账最容易出错的是边界分支（例如「GM 已定案但游戏服有流水无命令记录」
 * 或「同一命令 id 载荷摘要不一致」）。抽成纯函数后，每条高危分支都能在单测里毫秒级覆盖，
 * 并可单独做 1:1 故障注入验证。
 *
 * <p><b>并发</b>：无状态纯函数，可安全并发调用。
 */
public final class ItemReconciler {

    private static final String GM_COMMITTED = "COMMITTED";
    private static final String GM_REJECTED = "REJECTED";
    private static final String GM_EXPIRED = "EXPIRED";
    private static final String GM_CANCELLED = "CANCELLED";
    private static final String GM_ACCEPTED = "ACCEPTED";
    private static final String GM_PROCESSING = "PROCESSING";
    private static final String GM_UNKNOWN = "UNKNOWN";

    private static final String RESULT_SUCCESS = "SUCCESS";

    private ItemReconciler() {
    }

    /**
     * 对账单条明细。
     *
     * @param gmCommand     GM 侧命令记录
     * @param serverCommand 游戏服 {@code user_item_command} 记录（缺失时为 {@code null}）
     * @param ledgerRows    游戏服 {@code user_item_ledger} 中该命令的行数
     * @param status        对账结论
     * @param note          人可读的诊断说明（解释为何归入此状态以及建议动作）
     */
    public record ItemEntry(
            GmCommand gmCommand,
            ServerCommand serverCommand,
            int ledgerRows,
            ReconcileStatus status,
            String note) {

        public ItemEntry {
            Objects.requireNonNull(gmCommand, "gmCommand 不能为 null");
            Objects.requireNonNull(status, "status 不能为 null");
            Objects.requireNonNull(note, "note 不能为 null");
        }
    }

    /**
     * 一次对账运行的不可变汇总报告。
     *
     * @param entries 全部命令的对账明细（保持输入顺序）
     * @param counts  按 {@link ReconcileStatus} 统计的条数
     */
    public record Report(
            List<ItemEntry> entries,
            Map<ReconcileStatus, Integer> counts) {

        public Report {
            entries = Collections.unmodifiableList(new ArrayList<>(
                    Objects.requireNonNull(entries, "entries 不能为 null")));
            EnumMap<ReconcileStatus, Integer> copy = new EnumMap<>(ReconcileStatus.class);
            for (ReconcileStatus status : ReconcileStatus.values()) {
                copy.put(status, counts.getOrDefault(status, 0));
            }
            counts = Collections.unmodifiableMap(copy);
        }

        /** 全部待关注（缺失 / 未决 / 异常）的条数。 */
        public int attentionCount() {
            int total = 0;
            for (Map.Entry<ReconcileStatus, Integer> entry : counts.entrySet()) {
                if (entry.getKey().needsAttention()) {
                    total += entry.getValue();
                }
            }
            return total;
        }

        /** 是否存在任何需要运维关注的差异或异常。 */
        public boolean hasIssues() {
            return attentionCount() > 0;
        }
    }

    /**
     * 逐条比对 GM 命令与游戏服命令记录、审计流水。
     *
     * @param gmCommands     时间窗口内的 GM 命令列表
     * @param serverCommands 按 {@code commandId} 索引的游戏服命令记录
     * @param ledgers        按 {@code commandId} 索引的游戏服流水摘要
     * @return 对账报告
     */
    public static Report reconcile(
            List<GmCommand> gmCommands,
            Map<String, ServerCommand> serverCommands,
            Map<String, LedgerSummary> ledgers) {
        Objects.requireNonNull(gmCommands, "gmCommands 不能为 null");
        Objects.requireNonNull(serverCommands, "serverCommands 不能为 null");
        Objects.requireNonNull(ledgers, "ledgers 不能为 null");

        List<ItemEntry> entries = new ArrayList<>(gmCommands.size());
        EnumMap<ReconcileStatus, Integer> counts = new EnumMap<>(ReconcileStatus.class);
        for (ReconcileStatus status : ReconcileStatus.values()) {
            counts.put(status, 0);
        }

        for (GmCommand gm : gmCommands) {
            ServerCommand server = serverCommands.get(gm.commandId());
            LedgerSummary ledger = ledgers.get(gm.commandId());
            ItemEntry entry = classify(gm, server, ledger);
            entries.add(entry);
            counts.put(entry.status(), counts.get(entry.status()) + 1);
        }
        return new Report(entries, counts);
    }

    private static ItemEntry classify(GmCommand gm, ServerCommand server, LedgerSummary ledger) {
        int ledgerRows = ledger == null ? 0 : ledger.rowCount();

        // 先检查流水本身是否与 GM 侧的 userId/payloadDigest 冲突（无论命令表有没有，身份错位都是最高危异常）。
        if (ledger != null && ledgerRows > 0) {
            if (!ledger.userIds().equals(java.util.Set.of(gm.userId()))
                    || !ledger.payloadDigests().equals(java.util.Set.of(gm.payloadDigest()))) {
                return new ItemEntry(gm, server, ledgerRows, ReconcileStatus.MISMATCH_PAYLOAD_OR_USER,
                        "游戏服流水中的 userId/payloadDigest 与 GM 意图不一致：ledgerUsers="
                                + ledger.userIds() + " ledgerDigests=" + ledger.payloadDigests());
            }
        }

        // 游戏服命令记录存在时的比对
        if (server != null) {
            if (server.userId() != gm.userId() || !server.payloadDigest().equals(gm.payloadDigest())) {
                return new ItemEntry(gm, server, ledgerRows, ReconcileStatus.MISMATCH_PAYLOAD_OR_USER,
                        "游戏服命令记录与 GM 意图不一致：serverUser=" + server.userId()
                                + " serverDigest=" + server.payloadDigest());
            }
            return classifyWhenServerCommandExists(gm, server, ledgerRows);
        }

        // 游戏服命令记录缺失，但流水已存在：半落库或命令记录表已被清理，禁止盲目重试！
        if (ledgerRows > 0) {
            return new ItemEntry(gm, null, ledgerRows, ReconcileStatus.ANOMALY_LEDGER_WITHOUT_COMMAND,
                    "游戏服 user_item_command 缺失，但 user_item_ledger 已有 " + ledgerRows
                            + " 行；可能是半落库或命令表已过期清理，严禁盲目重试，请人工核对余额与流水");
        }

        // 两侧游戏服表均无记录
        return classifyWhenMissingOnServer(gm);
    }

    private static ItemEntry classifyWhenServerCommandExists(
            GmCommand gm, ServerCommand server, int ledgerRows) {
        String gmStatus = gm.status();
        if (GM_COMMITTED.equals(gmStatus)) {
            if (!RESULT_SUCCESS.equals(server.result())) {
                return new ItemEntry(gm, server, ledgerRows, ReconcileStatus.MISMATCH_RESULT,
                        "GM 状态为 COMMITTED，但游戏服记录的结论是 " + server.result());
            }
            if (gm.resultCode() != null && !gm.resultCode().isBlank()
                    && !gm.resultCode().equals(server.result())) {
                return new ItemEntry(gm, server, ledgerRows, ReconcileStatus.MISMATCH_RESULT,
                        "GM 记录的 resultCode=" + gm.resultCode()
                                + " 与游戏服结论 " + server.result() + " 不一致");
            }
            return new ItemEntry(gm, server, ledgerRows, ReconcileStatus.MATCHED,
                    "已对齐（ledgerRows=" + ledgerRows + "）");
        }

        if (GM_ACCEPTED.equals(gmStatus) || GM_PROCESSING.equals(gmStatus) || GM_UNKNOWN.equals(gmStatus)) {
            return new ItemEntry(gm, server, ledgerRows, ReconcileStatus.PENDING_ALREADY_ON_SERVER,
                    "GM 状态仍为 " + gmStatus + "，但游戏服已落库（result=" + server.result()
                            + "）；可用原 commandId 重试让 GM 同步终态，不可换新 id");
        }

        if (GM_REJECTED.equals(gmStatus) || GM_EXPIRED.equals(gmStatus) || GM_CANCELLED.equals(gmStatus)) {
            if (RESULT_SUCCESS.equals(server.result())) {
                return new ItemEntry(gm, server, ledgerRows, ReconcileStatus.MISMATCH_RESULT,
                        "GM 状态为 " + gmStatus + "，但游戏服实际已成功落库（result=SUCCESS），需人工核查是否误发");
            }
            if (GM_REJECTED.equals(gmStatus)
                    && (gm.resultCode() == null || gm.resultCode().isBlank()
                            || gm.resultCode().equals(server.result()))) {
                return new ItemEntry(gm, server, ledgerRows, ReconcileStatus.TERMINAL_NO_GRANT_MATCHED,
                        "双方均为拒绝结论（result=" + server.result() + "）");
            }
            return new ItemEntry(gm, server, ledgerRows, ReconcileStatus.MISMATCH_RESULT,
                    "GM 状态为 " + gmStatus + "（resultCode=" + gm.resultCode()
                            + "），游戏服记录为 " + server.result());
        }

        return new ItemEntry(gm, server, ledgerRows, ReconcileStatus.MISMATCH_RESULT,
                "不认识的 GM 状态：" + gmStatus + "（游戏服 result=" + server.result() + "）");
    }

    private static ItemEntry classifyWhenMissingOnServer(GmCommand gm) {
        String gmStatus = gm.status();
        if (GM_COMMITTED.equals(gmStatus)) {
            return new ItemEntry(gm, null, 0, ReconcileStatus.MISSING_ON_SERVER,
                    "GM 已记为 COMMITTED，但游戏服 user_item_command 与流水表均无记录；"
                            + "疑似命中 write-behind 崩溃窗口（或命令表已被清理），确认未清理后可用原 commandId 重试");
        }
        if (GM_ACCEPTED.equals(gmStatus) || GM_PROCESSING.equals(gmStatus) || GM_UNKNOWN.equals(gmStatus)) {
            return new ItemEntry(gm, null, 0, ReconcileStatus.PENDING_MISSING_ON_SERVER,
                    "GM 状态为 " + gmStatus + " 且游戏服无记录；确认游戏服就绪后可用原 commandId 重试");
        }
        if (GM_REJECTED.equals(gmStatus) || GM_EXPIRED.equals(gmStatus) || GM_CANCELLED.equals(gmStatus)) {
            return new ItemEntry(gm, null, 0, ReconcileStatus.TERMINAL_NO_GRANT_MATCHED,
                    "GM 终态为 " + gmStatus + "，游戏服无发放记录（一致）");
        }
        return new ItemEntry(gm, null, 0, ReconcileStatus.MISMATCH_RESULT,
                "不认识的 GM 状态：" + gmStatus + "（游戏服无记录）");
    }
}
