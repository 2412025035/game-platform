package com.zyd.game.rpc.useritem;

/**
 * 发放应答：{@code user.item.grant}。
 *
 * <h2>为什么应答里要带 {@code commandId}</h2>
 * 调用方可能并发发出多条命令，应答到达顺序不确定。回显 {@code commandId} 让调用方
 * 能把应答对回请求 —— 少了它，两个请求的应答只能靠「谁先发」猜。
 *
 * <h2>为什么 {@code outcome} 与 {@code resultCode} 是两个字段</h2>
 * {@code outcome} 回答「这笔命令定案了没有」，{@code resultCode} 回答「业务结论是什么」。
 * 两者混成一个字段，就会让「已定案但业务拒绝」和「没定案、要再查」看起来一样 ——
 * 而这两种情况调用方的动作完全相反（前者归档，后者按原 {@code commandId} 重查）。
 *
 * @param commandId 原样回显请求里的命令身份
 * @param outcome   定案状态，见下面的常量
 * @param resultCode 业务结论码（{@code ItemResult} 的名字，例如 {@code SUCCESS} / {@code EXCEED_LIMIT}；
 *                   离线转邮件成功为 {@code MAILED}）；
 *                   另有两个归属层拒绝码 {@code MIGRATING} / {@code NOT_OWNER}，它们同样是「确定没执行」，
 *                   但调用方动作不同：前者等切主完成后按原 {@code commandId} 重试，后者先改路由/等切主
 * @param message   人读说明（拒绝原因、超出多少…）；成功时为空串
 * @param revision  在线库存成功后的所有者缓存修订号；离线邮件/拒绝/未执行时为 0（未知）
 */
public record ItemGrantReply(String commandId, String outcome, String resultCode, String message,
                             long revision) {

    public ItemGrantReply {
        if (revision < 0) {
            throw new IllegalArgumentException("revision 不能为负：" + revision);
        }
    }

    /**
     * 已定案：游戏服已接受并成功执行（或这条命令之前已经成功过，本次是重放）。
     *
     * <p>{@code resultCode=SUCCESS} 时，在线库存变更已在所有者内存快照发布；
     * {@code resultCode=MAILED} 时，离线发放已写入邮件、等待玩家领取。
     * <b>两者都不表示在线库存与命令记录已共同持久化提交</b>；在线余额可能尚未刷库。
     *
     * <p>「重放」也归到这里，因为对调用方来说结论相同 —— 资产结论只有一份，可以归档。
     */
    public static final String OUTCOME_COMMITTED = "COMMITTED";

    /**
     * 已定案：确定没有执行（定义不存在、超出上限、数量非法…）。
     *
     * <p>调用方可以归档并展示原因，<b>不要</b>用同一个 {@code commandId} 再发一次 ——
     * 同样的输入只会得到同样的拒绝。
     */
    public static final String OUTCOME_REJECTED = "REJECTED";

    /**
     * 未定案：服务端没能给出结论（超时、连接中断、执行结果无法确认）。
     *
     * <p><b>这个值不会从服务端的正常路径产生</b>（服务端能算出来就一定给前两种）；
     * 它是给调用方在自己的失败分支里填的，用来保证「未定案」也有一个明确的值可记，
     * 而不是被写成 {@code REJECTED}。按 {@code reliable-delivery-design-2026-11-24.md} §2，
     * 未定案的动作是「按原 {@code commandId} 重查」，不是换 id 重发。
     */
    public static final String OUTCOME_UNKNOWN = "UNKNOWN";
}
