package com.zyd.game.rpc.userpay;

/**
 * 支付发货应答：{@code user.pay.deliver}。
 *
 * <h2>为什么是三态而不是布尔</h2>
 * {@code outcome} 回答「这笔命令定案了没有」，{@code resultCode} 回答「业务结论是什么」。
 * 混成一个字段会让「已定案但业务拒绝」和「没定案、要再查」看起来一样，
 * 而调用方对它们的动作完全相反：前者归档，后者必须按原 {@code commandId} 重查
 * （见 {@code archive/plans/done/reliable-delivery-design-2026-11-24.md} §2）。
 *
 * <h2>为什么回显 {@code commandId}</h2>
 * 支付进程可能并发投递多笔订单，应答到达顺序不确定。回显让调用方能把应答对回订单。
 *
 * @param commandId 原样回显请求里的命令身份
 * @param outcome   {@link #OUTCOME_COMMITTED} / {@link #OUTCOME_REJECTED} / {@link #OUTCOME_UNKNOWN}
 * @param resultCode 业务结论码（例如 {@code OK} / {@code DUPLICATE} / {@code COMMAND_ID_CONFLICT}）
 * @param message   人读说明；成功时为空串
 */
public record PayDeliverReply(String commandId, String outcome, String resultCode, String message) {

    /**
     * 已定案：游戏服已接受发货成功（含幂等重放）。
     * 在线库存场景是所有者内存口径、离线邮件场景是邮件已入库；
     * 不代表在线库存与命令记录已共同持久化提交。
     */
    public static final String OUTCOME_COMMITTED = "COMMITTED";

    /** 已定案：确定没有执行。不要用同一个 {@code commandId} 再发一次。 */
    public static final String OUTCOME_REJECTED = "REJECTED";

    /**
     * 未定案：结果无法确认。
     *
     * <p>服务端能算出来就一定给前两种；这个值由调用方在超时/断连分支自己记，
     * 用来保证「未定案」有一个明确的值，而不是被写成 {@code REJECTED}。
     */
    public static final String OUTCOME_UNKNOWN = "UNKNOWN";

    public PayDeliverReply {
        if (commandId == null || commandId.isBlank()) {
            throw new IllegalArgumentException("commandId 不能为空");
        }
        if (!OUTCOME_COMMITTED.equals(outcome) && !OUTCOME_REJECTED.equals(outcome)
                && !OUTCOME_UNKNOWN.equals(outcome)) {
            throw new IllegalArgumentException("outcome 只能是三态之一，实际：" + outcome);
        }
        if (resultCode == null || resultCode.isBlank()) {
            throw new IllegalArgumentException("resultCode 不能为空：归档与告警都靠它区分原因");
        }
        message = message == null ? "" : message;
    }

    /** 成功（含幂等重放）。{@code resultCode} 用 {@code OK} 或 {@code DUPLICATE} 区分是否首次。 */
    public static PayDeliverReply committed(String commandId, String resultCode) {
        return new PayDeliverReply(commandId, OUTCOME_COMMITTED, resultCode, "");
    }

    /** 明确拒绝：调用方归档并展示原因，不自动重试。 */
    public static PayDeliverReply rejected(String commandId, String resultCode, String message) {
        return new PayDeliverReply(commandId, OUTCOME_REJECTED, resultCode, message);
    }
}
