package com.zyd.game.misc.item.reconcile;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;

/**
 * 对账所需的不可变只读数据快照记录集合。
 *
 * <p><b>定位</b>：将 JDBC 读取结果与 {@link ItemReconciler} 纯计算逻辑解耦，
 * 使所有边界分支都可以在无数据库环境下做确定性单元测试。
 * <b>并发</b>：所有记录均为不可变值对象，可安全跨线程共享。
 */
public final class ReconcileRecords {

    private ReconcileRecords() {
    }

    /**
     * {@code gm_item_command} 表的一行只读投影。
     *
     * @param commandId     命令幂等键
     * @param operator      发起操作员
     * @param userId        目标用户 id
     * @param reason        变更原因
     * @param itemsText     规范化发放意图文本
     * @param payloadDigest 载荷 SHA-256 摘要
     * @param status        GM 状态机状态（{@code COMMITTED}/{@code UNKNOWN} 等）
     * @param resultCode    GM 记录的业务结论码（可能为 {@code null}）
     * @param attemptCount  派发尝试次数
     * @param createdAtMs   受理时间戳（毫秒）
     * @param updatedAtMs   最近更新时间戳（毫秒）
     * @param finishedAtMs  定案时间戳（毫秒，未定案时为 {@code null}）
     */
    public record GmCommand(
            String commandId,
            String operator,
            long userId,
            String reason,
            String itemsText,
            String payloadDigest,
            String status,
            String resultCode,
            int attemptCount,
            long createdAtMs,
            long updatedAtMs,
            Long finishedAtMs) {

        public GmCommand {
            Objects.requireNonNull(commandId, "commandId 不能为 null");
            Objects.requireNonNull(operator, "operator 不能为 null");
            Objects.requireNonNull(reason, "reason 不能为 null");
            Objects.requireNonNull(itemsText, "itemsText 不能为 null");
            Objects.requireNonNull(payloadDigest, "payloadDigest 不能为 null");
            Objects.requireNonNull(status, "status 不能为 null");
        }
    }

    /**
     * 游戏服 {@code user_item_command} 表的一行只读投影。
     *
     * @param commandId     命令幂等键
     * @param userId        目标用户 id
     * @param payloadDigest 载荷 SHA-256 摘要
     * @param result        游戏服记录的结论名（例如 {@code SUCCESS}）
     * @param createdAtMs   受理时间戳（毫秒）
     */
    public record ServerCommand(
            String commandId,
            long userId,
            String payloadDigest,
            String result,
            long createdAtMs) {

        public ServerCommand {
            Objects.requireNonNull(commandId, "commandId 不能为 null");
            Objects.requireNonNull(payloadDigest, "payloadDigest 不能为 null");
            Objects.requireNonNull(result, "result 不能为 null");
        }
    }

    /**
     * 游戏服 {@code user_item_ledger} 按 {@code CommandId} 聚合后的只读摘要。
     *
     * @param commandId      命令幂等键
     * @param rowCount       该命令在流水表中的行数（大于 0 表示已落流水）
     * @param userIds        流水行中出现过的全部用户 id（正常应只有 1 个）
     * @param payloadDigests 流水行中出现过的全部载荷摘要（正常应只有 1 个）
     */
    public record LedgerSummary(
            String commandId,
            int rowCount,
            Set<Long> userIds,
            Set<String> payloadDigests) {

        public LedgerSummary {
            Objects.requireNonNull(commandId, "commandId 不能为 null");
            if (rowCount < 0) {
                throw new IllegalArgumentException("rowCount 不能为负：" + rowCount);
            }
            userIds = Collections.unmodifiableSet(new LinkedHashSet<>(
                    Objects.requireNonNull(userIds, "userIds 不能为 null")));
            payloadDigests = Collections.unmodifiableSet(new LinkedHashSet<>(
                    Objects.requireNonNull(payloadDigests, "payloadDigests 不能为 null")));
        }
    }
}
