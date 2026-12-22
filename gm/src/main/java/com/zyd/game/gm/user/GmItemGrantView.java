package com.zyd.game.gm.user;

/**
 * 发放应答（{@code user.item.grant} 的 GM 侧视图）。
 *
 * <p>与协议层的 {@code ItemGrantReply} 一一对应，只是换了包：GM 的控制器与页面不该直接依赖
 * {@code server-rpc} 的传输对象 —— 那种耦合会让「改线格式」看起来像「改页面」。
 *
 * <p><b>{@code outcome} 与 {@code resultCode} 不能合成一个字段</b>：前者回答「这笔命令定案了没有」，
 * 后者回答「业务结论是什么」。合成一个之后，「已定案但业务拒绝」与「未定案、要再查」
 * 会长得一样，而调用方对两者的动作相反（归档 vs 按原身份重查）。
 *
 * @param commandId  原样回显的命令身份
 * @param outcome    {@link #OUTCOME_COMMITTED} / {@link #OUTCOME_REJECTED} / {@link #OUTCOME_UNKNOWN}
 * @param resultCode 业务结论码（{@code SUCCESS} / {@code EXCEED_LIMIT} / {@code COMMAND_CONFLICT} …）
 * @param message    人读说明；成功时为空串
 * @param revision   在线库存成功后的所有者缓存修订号；离线/拒绝/旧对端时为 0（未知）
 */
public record GmItemGrantView(String commandId, String outcome, String resultCode, String message,
                              long revision) {

    public GmItemGrantView {
        if (revision < 0) {
            throw new IllegalArgumentException("revision 不能为负：" + revision);
        }
    }

    /**
     * 已定案：游戏服已返回成功（含重放）。{@code SUCCESS} 是在线内存口径，
     * {@code MAILED} 是邮件已入库；均不代表在线库存已完成持久化提交。
     */
    public static final String OUTCOME_COMMITTED = "COMMITTED";

    /** 已定案：确定没有执行。 */
    public static final String OUTCOME_REJECTED = "REJECTED";

    /** 未定案：调用方没拿到结论（超时 / 连接中断），要按原身份重查。 */
    public static final String OUTCOME_UNKNOWN = "UNKNOWN";
}
