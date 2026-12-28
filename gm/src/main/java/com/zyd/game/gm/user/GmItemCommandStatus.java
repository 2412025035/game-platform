package com.zyd.game.gm.user;

/**
 * <b>一条 GM 物品发放命令的推进状态</b>（{@code gm_item_command.Status}）。
 *
 * <p>取值与语义按 {@code archive/plans/done/reliable-delivery-design-2026-11-24.md} §2 冻结，改名字要一起改
 * DDL 注释、文档与 GM 页面。
 *
 * <h2>允许的迁移</h2>
 * <ul>
 *   <li>{@link #PREVIEW} → {@link #ACCEPTED}（二次确认成功，或等待/免审批）/ {@link #EXPIRED}（超过预览有效期）；</li>
 *   <li>{@link #ACCEPTED} → {@link #PROCESSING}（领取派发权）、{@link #CANCELLED} /
 *       {@link #EXPIRED}（只在<b>确定没派发过</b>时）；</li>
 *   <li>{@link #PROCESSING} → {@link #COMMITTED} / {@link #REJECTED} / {@link #UNKNOWN}；</li>
 *   <li>{@link #UNKNOWN} → {@link #PROCESSING}（按原 {@code commandId} 重查/重试）；</li>
 *   <li>{@link #COMMITTED} / {@link #REJECTED} / {@link #EXPIRED} / {@link #CANCELLED} 是终态，
 *       <b>不再迁移</b>。</li>
 * </ul>
 *
 * <h2>为什么 {@code UNKNOWN} 不能当成「没执行」</h2>
 * 超时、连接中断时请求可能已经到达并成功执行。把它写成 {@link #REJECTED}（= 确定没执行）会让
 * 人换一个新的 {@code commandId} 重发，于是同一笔奖励发两次；正确动作是按<b>原身份</b>查询，
 * 由游戏服的 {@code user_item_command} 给出权威结论。
 */
public enum GmItemCommandStatus {

    /**
     * 预览草稿：已向用户所有者取得真实预览并持久化，等待同一次人工“二次确认”。
     * <b>不可派发</b>（{@link #isDispatchable()} 为 false），也不进入“未定案”清单。
     */
    PREVIEW,

    /** GM 已持久受理（经二次确认或旧流程），尚未派发或尚未证明游戏服成功执行；可按原身份推进。 */
    ACCEPTED,

    /** 已领取派发权、正在执行；不再启动第二次并行副作用（租约过期除外）。 */
    PROCESSING,

    /**
     * 游戏服已给出成功定案（含幂等重放）：首次在线 {@code SUCCESS} 已在所有者内存快照发布，
     * 重放返回已记录的成功结论且不重复改余额；{@code MAILED} 表示离线发放已写入邮件、等待领取。
     *
     * <p><b>不等于在线库存与命令记录已持久化提交</b>：前者可能仍在刷库队列中，
     * 进程崩溃会丢失一个刷库间隔内的变更；邮件分支则以邮件表已写入为准。
     */
    COMMITTED,

    /** 已确定未执行（业务拒绝、参数非法、本进程没配管理库或没配对端）。不自动重试。 */
    REJECTED,

    /** 超时 / 连接中断 / 执行结果无法确认；先按原身份查询，不换 id 重发。 */
    UNKNOWN,

    /** 超过有效期且确定没派发过。 */
    EXPIRED,

    /** 操作员在派发前撤回。 */
    CANCELLED;

    /** 是否终态（定案后不再迁移）。 */
    public boolean isFinal() {
        return this == COMMITTED || this == REJECTED || this == EXPIRED || this == CANCELLED;
    }

    /**
     * 是否允许（重新）派发。
     *
     * <p>{@link #PROCESSING} 不在这里：它要先经过租约判定（见
     * {@code JdbcGmItemCommandStore#claimForDispatch}），否则两个操作员同时点重试会各发一次。
     */
    public boolean isDispatchable() {
        return this == ACCEPTED || this == UNKNOWN;
    }
}
