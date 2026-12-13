package com.zyd.game.rpc.usercall;

/**
 * 一次<b>踢人</b>任务的结果（跨进程）。
 *
 * <p><b>{@code reason} 是机器可读的</b>：调用方按它决定动作（重试 / 换目标 / 报错）。
 * 常见值见常量；自定义原因也应保持「大写 + 下划线」的形状，便于日志与告警匹配。
 *
 * @param kicked 是否真的把该用户的会话踢下线（{@code false} 时看 {@code reason}）
 * @param reason 机器可读原因（{@code OK} / {@code USER_OFFLINE} / {@code DUPLICATE} /
 *               {@code EXECUTION_FAILED} / {@code REQUEST_ID_CONFLICT} / 自定义）
 */
public record KickOutReply(boolean kicked, String reason) {

    /** 成功踢下线。 */
    public static final String OK = "OK";

    /** 目标进程没有这个在线用户（<b>必须显式</b>，不能静默成功）。 */
    public static final String USER_OFFLINE = "USER_OFFLINE";

    /**
     * 同一 {@code requestId} <b>仍在执行中</b>，还没有结论。
     *
     * <p><b>不要把它当成成功</b>：调用方拿到它只能说明「别的地方正在处理」，处理结果未知。
     * 已有的结论（成功或不在线）会原样重放，不会返回这个值 —— 所以它出现即「尚未定案」。
     */
    public static final String DUPLICATE = "DUPLICATE";

    /**
     * 本进程执行时抛了异常：<b>结果未知且不再自动重放</b>。
     *
     * <p>记为终态是为了守住 at-most-once：异常可能发生在副作用之后，自动重试会重复执行。
     * 调用方应先核实（例如查用户是否还在线），要重来必须换一个新的 {@code requestId}。
     */
    public static final String EXECUTION_FAILED = "EXECUTION_FAILED";

    /**
     * 同一 {@code requestId} 配了<b>不同的请求内容</b>（例如换了目标用户）：既没有执行，也没有重放结论。
     *
     * <p>它几乎总是说明调用方的幂等键生成有误（一批操作共用了同一个 id）。调用方要为不同的内容
     * 换一个新的 {@code requestId}；原样重发只会一直得到这个结论。
     */
    public static final String REQUEST_ID_CONFLICT = "REQUEST_ID_CONFLICT";

    public KickOutReply {
        if (reason == null || reason.isBlank()) {
            throw new IllegalArgumentException("reason 不能为空（调用方按它决定动作）");
        }
    }

    public static KickOutReply ok() {
        return new KickOutReply(true, OK);
    }

    public static KickOutReply userOffline() {
        return new KickOutReply(false, USER_OFFLINE);
    }

    public static KickOutReply duplicate() {
        return new KickOutReply(false, DUPLICATE);
    }

    public static KickOutReply executionFailed() {
        return new KickOutReply(false, EXECUTION_FAILED);
    }

    public static KickOutReply requestIdConflict() {
        return new KickOutReply(false, REQUEST_ID_CONFLICT);
    }
}
