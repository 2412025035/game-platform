package com.zyd.game.misc.item.reconcile;

/**
 * 单条 GM 物品发放命令的只读对账结论。
 *
 * <p><b>定位</b>：对账报告的分类枚举，供 {@link ItemReconciler}、{@link ItemReconcileReportWriter}
 * 与运维巡检脚本使用。每个状态对应明确的动作边界，避免运维把「未落库」与「载荷冲突」混为一谈。
 */
public enum ReconcileStatus {

    /** GM 为 {@code COMMITTED}，且游戏服 {@code user_item_command} 已落库并核对一致。 */
    MATCHED(false, false),

    /** GM 为终态失败/取消（{@code REJECTED}/{@code EXPIRED}/{@code CANCELLED}），与游戏服侧无矛盾。 */
    TERMINAL_NO_GRANT_MATCHED(false, false),

    /**
     * <b>典型崩溃窗口命中</b>：GM 为 {@code COMMITTED}，但游戏服 {@code user_item_command} 与
     * {@code user_item_ledger} 均查不到该命令。可能因游戏服内存生效后未及刷库即崩溃
     * （或 {@code user_item_command} 已被清理），核实未清理后可用<b>原 {@code commandId}</b> 重试。
     */
    MISSING_ON_SERVER(true, true),

    /**
     * GM 仍为未定案（{@code ACCEPTED}/{@code PROCESSING}/{@code UNKNOWN}），
     * 游戏服侧也未查到任何记录。可核实游戏服存活后按<b>原 {@code commandId}</b> 重试派发。
     */
    PENDING_MISSING_ON_SERVER(true, true),

    /**
     * GM 仍为未定案（{@code ACCEPTED}/{@code PROCESSING}/{@code UNKNOWN}），
     * 但游戏服 {@code user_item_command} 已有核对一致的记录。说明执行已落库、仅回执丢失 ——
     * 可用<b>原 {@code commandId}</b> 触发 GM 重试以靠游戏服幂等重放回填终态，绝不可换新 id 重发。
     */
    PENDING_ALREADY_ON_SERVER(true, true),

    /**
     * <b>半落库或命令表已清理异常</b>：游戏服 {@code user_item_command} 缺失，但
     * {@code user_item_ledger} 存在该 {@code commandId} 的流水。严禁盲目重试（会绕过判重导致双发），
     * 必须人工核对 {@code user_item} 余额与流水。
     */
    ANOMALY_LEDGER_WITHOUT_COMMAND(true, false),

    /**
     * <b>高危异常</b>：同一 {@code commandId} 在两侧的 {@code userId} 或 {@code payloadDigest} 不一致。
     * 严禁自动重试，必须人工排查命令 id 复用或数据污染原因。
     */
    MISMATCH_PAYLOAD_OR_USER(true, false),

    /**
     * <b>结论矛盾异常</b>：GM 状态与游戏服 {@code user_item_command.Result} 不相容
     * （例如 GM 记为 {@code REJECTED}/{@code CANCELLED} 但游戏服记为 {@code SUCCESS}，
     * 或 GM 记为 {@code COMMITTED} 但游戏服记为非成功码）。必须人工排查。
     */
    MISMATCH_RESULT(true, false);

    private final boolean needsAttention;
    private final boolean retrySafeWithSameId;

    ReconcileStatus(boolean needsAttention, boolean retrySafeWithSameId) {
        this.needsAttention = needsAttention;
        this.retrySafeWithSameId = retrySafeWithSameId;
    }

    /** 是否需要运维关注（非正常对齐）。CLI 出现任一此类记录时以非零码退出。 */
    public boolean needsAttention() {
        return needsAttention;
    }

    /**
     * 在确认 {@code user_item_command} 未被清理的前提下，是否允许用<b>原 {@code commandId}</b>
     * 经 GM 重试口推进（不换 id、靠游戏服幂等键兜底）。
     */
    public boolean retrySafeWithSameId() {
        return retrySafeWithSameId;
    }
}
