package com.zyd.game.misc.item.reconcile;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import com.zyd.game.misc.item.reconcile.ItemReconciler.ItemEntry;
import com.zyd.game.misc.item.reconcile.ItemReconciler.Report;
import com.zyd.game.misc.item.reconcile.ReconcileRecords.GmCommand;
import com.zyd.game.misc.item.reconcile.ReconcileRecords.ServerCommand;

/**
 * <b>对账报告落盘渲染器</b>：把 {@link Report} 写成机器可读的 {@code reconcile.tsv} 与
 * 人可读的 {@code summary.txt}（均为无 BOM UTF-8）。
 *
 * <p><b>为什么必须落盘而不只打印到控制台</b>：对账结果是后续人工裁决与按原 {@code commandId}
 * 重试的依据；控制台输出会随终端滚动丢失，且无法导入表格做筛选。
 *
 * <p><b>并发</b>：无状态工具类，方法可并发调用（不同输出目录互不干扰）。
 */
public final class ItemReconcileReportWriter {

    public static final String TSV_FILE = "reconcile.tsv";
    public static final String SUMMARY_FILE = "summary.txt";

    private ItemReconcileReportWriter() {
    }

    /**
     * 写出结果路径。
     *
     * @param tsvPath     TSV 明细文件绝对路径
     * @param summaryPath 摘要文件绝对路径
     */
    public record WrittenFiles(Path tsvPath, Path summaryPath) {
    }

    /**
     * 将报告落盘到 {@code outputDir}（目录不存在时自动创建）。
     *
     * @param outputDir 输出目录
     * @param sinceMs   对账起始毫秒时间戳
     * @param untilMs   对账截止毫秒时间戳
     * @param report    对账报告
     * @return 写出的两个文件路径
     * @throws IOException 写文件失败
     */
    public static WrittenFiles write(Path outputDir, long sinceMs, long untilMs, Report report) throws IOException {
        Objects.requireNonNull(outputDir, "outputDir 不能为 null");
        Objects.requireNonNull(report, "report 不能为 null");
        Files.createDirectories(outputDir);

        Path tsvPath = outputDir.resolve(TSV_FILE).toAbsolutePath().normalize();
        Path summaryPath = outputDir.resolve(SUMMARY_FILE).toAbsolutePath().normalize();
        Files.writeString(tsvPath, renderTsv(report), StandardCharsets.UTF_8);
        Files.writeString(summaryPath, renderSummary(sinceMs, untilMs, report), StandardCharsets.UTF_8);
        return new WrittenFiles(tsvPath, summaryPath);
    }

    /** 渲染机器可读 TSV（列分隔符为制表符，值中的制表符与换行会被清洗为空格）。 */
    public static String renderTsv(Report report) {
        StringBuilder sb = new StringBuilder();
        sb.append("commandId\tstatus\tneedsAttention\tretrySafeWithSameId\tgmStatus\tgmResultCode")
                .append("\tserverResult\tledgerRows\tuserId\toperator\treason\titemsText")
                .append("\tattemptCount\tupdatedAtMs\tnote\n");
        for (ItemEntry entry : report.entries()) {
            GmCommand gm = entry.gmCommand();
            ServerCommand server = entry.serverCommand();
            sb.append(clean(gm.commandId())).append('\t')
                    .append(entry.status().name()).append('\t')
                    .append(entry.status().needsAttention()).append('\t')
                    .append(entry.status().retrySafeWithSameId()).append('\t')
                    .append(clean(gm.status())).append('\t')
                    .append(clean(gm.resultCode())).append('\t')
                    .append(server == null ? "" : clean(server.result())).append('\t')
                    .append(entry.ledgerRows()).append('\t')
                    .append(gm.userId()).append('\t')
                    .append(clean(gm.operator())).append('\t')
                    .append(clean(gm.reason())).append('\t')
                    .append(clean(gm.itemsText())).append('\t')
                    .append(gm.attemptCount()).append('\t')
                    .append(gm.updatedAtMs()).append('\t')
                    .append(clean(entry.note())).append('\n');
        }
        return sb.toString();
    }

    /** 渲染运维可直接阅读的汇总摘要（含计数、高危异常清单、可按原 id 重试清单与边界说明）。 */
    public static String renderSummary(long sinceMs, long untilMs, Report report) {
        StringBuilder sb = new StringBuilder();
        sb.append("=== 物品崩溃窗口对账报告（只读） ===\n");
        sb.append("时间窗口(UpdatedAtMs): ")
                .append(sinceMs).append(" (").append(Instant.ofEpochMilli(sinceMs)).append(") .. ")
                .append(untilMs).append(" (").append(Instant.ofEpochMilli(untilMs)).append(")\n");
        sb.append("检查命令总数: ").append(report.entries().size()).append('\n');
        sb.append("需关注条数: ").append(report.attentionCount()).append('\n');
        sb.append("\n--- 按状态统计 ---\n");
        for (ReconcileStatus status : ReconcileStatus.values()) {
            sb.append("  ").append(status.name()).append(": ")
                    .append(report.counts().getOrDefault(status, 0)).append('\n');
        }

        List<ItemEntry> retryCandidates = new ArrayList<>();
        List<ItemEntry> manualAnomalies = new ArrayList<>();
        for (ItemEntry entry : report.entries()) {
            if (!entry.status().needsAttention()) {
                continue;
            }
            if (entry.status().retrySafeWithSameId()) {
                retryCandidates.add(entry);
            } else {
                manualAnomalies.add(entry);
            }
        }

        sb.append("\n--- 高危异常（严禁自动重试，必须人工核查余额与流水）：").append(manualAnomalies.size()).append(" 条 ---\n");
        for (ItemEntry entry : manualAnomalies) {
            GmCommand gm = entry.gmCommand();
            sb.append("  [").append(entry.status().name()).append("] commandId=").append(gm.commandId())
                    .append(" userId=").append(gm.userId())
                    .append(" gmStatus=").append(gm.status())
                    .append(" ledgerRows=").append(entry.ledgerRows())
                    .append(" | ").append(entry.note()).append('\n');
        }

        sb.append("\n--- 可按原 commandId 核实后重试清单（不换 id）：").append(retryCandidates.size()).append(" 条 ---\n");
        for (ItemEntry entry : retryCandidates) {
            GmCommand gm = entry.gmCommand();
            sb.append("  [").append(entry.status().name()).append("] commandId=").append(gm.commandId())
                    .append(" userId=").append(gm.userId())
                    .append(" items=").append(gm.itemsText())
                    .append(" | ").append(entry.note()).append('\n');
        }

        sb.append("\n--- 读法与边界 ---\n");
        sb.append("  1. 本工具严格只读，不会修改任何库表。\n");
        sb.append("  2. 重试前提：确认游戏服 user_item_command 的清理保留窗口大于本次查询时间跨度；")
                .append("若旧记录已被清理，按原 id 重试将无法判重。\n");
        sb.append("  3. 本工具只覆盖 GM 发起的发放命令（gm_item_command），不含游戏内玩法写入。\n");
        return sb.toString();
    }

    private static String clean(String value) {
        if (value == null) {
            return "";
        }
        return value.replace('\t', ' ').replace('\r', ' ').replace('\n', ' ');
    }
}
