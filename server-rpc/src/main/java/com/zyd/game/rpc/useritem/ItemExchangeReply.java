package com.zyd.game.rpc.useritem;

/**
 * 同用户兑换应答：{@code user.item.exchange}。
 *
 * <p>{@code outcome} 是整单结论，{@code deductResult} / {@code grantResult} 分别是两侧的
 * 物品结果。{@code null} 表示这一步没有执行（例如扣减不足时发放根本没走），不能把它当成成功。
 *
 * <h2>调用方动作</h2>
 * <ul>
 *   <li>{@link #OUTCOME_COMPLETE}：两侧都完成，可归档；</li>
 *   <li>{@link #OUTCOME_REJECTED} / {@link #OUTCOME_NOT_ENOUGH}：本次没有产生资产写入，
 *       可展示原因；参数或定义问题未消除前不要用同一单号盲目重试；</li>
 *   <li>{@link #OUTCOME_CONFLICT}：同一单号的整单意图与已记录内容不同。<b>此前可能已有扣减</b>，
 *       不是「什么都没发生」；不得换新单号重提，应按原单号核对；</li>
 *   <li>{@link #OUTCOME_DEDUCTED_ONLY}：<b>扣减已生效、发放未完成</b>。必须按原
 *       {@code exchangeId} 重试补发，并告警/展示给调用方；不得当成「什么都没发生」，
 *       不得换新单号重提（会再次扣减）；</li>
 *   <li>{@link #OUTCOME_NEEDS_RECONCILE}：服务端发现旧记录或缺侧记录，无法安全自动续做；
 *       停止重试并按 {@code exchangeId} 人工对账。</li>
 * </ul>
 *
 * <p>超时、连接失败、Actor 执行超时等「结果未知」不构造本应答的确定结论：由互调层失败表达，
 * 调用方必须按原 {@code exchangeId} 重查/重试，不能换新单号。
 *
 * @param exchangeId   原样回显业务单号
 * @param outcome      整单结论码
 * @param deductResult 扣减侧 {@code ItemResult} / 归属拒绝码 / {@code COMMAND_CONFLICT}；null = 未执行
 * @param grantResult  发放侧 {@code ItemResult}；null = 未执行
 * @param message      人读说明；成功时为空串
 */
public record ItemExchangeReply(String exchangeId, String outcome, String deductResult,
                                String grantResult, String message) {

    /** 扣减与发放都已完成（含同单号重放）。 */
    public static final String OUTCOME_COMPLETE = "COMPLETE";

    /** 同单号换了整单载荷；此前可能已有扣减，必须核对而不是当作未执行。 */
    public static final String OUTCOME_CONFLICT = "CONFLICT";

    /** 扣减前/扣减时被拒；本次调用没有产生资产写入。 */
    public static final String OUTCOME_REJECTED = "REJECTED";

    /** 持有不足，确定没有扣减或发放。 */
    public static final String OUTCOME_NOT_ENOUGH = "NOT_ENOUGH";

    /** 扣减已记账、发放未完成；必须按原单号续做并让调用方看见。 */
    public static final String OUTCOME_DEDUCTED_ONLY = "DEDUCTED_ONLY";

    /** 历史记录无法证明完整意图，或发放/扣减记录缺侧；禁止自动重做，需人工对账。 */
    public static final String OUTCOME_NEEDS_RECONCILE = "NEEDS_RECONCILE";

    /** 同单号更换了扣减或发放清单。 */
    public static final String RESULT_COMMAND_CONFLICT = "COMMAND_CONFLICT";
}
