package com.zyd.game.rpc.account;

/**
 * 账号解析应答。
 *
 * <p><b>为什么要带 {@code created}</b>：调用方（登录网关）要回答客户端的 {@code firstLogin}，
 * 也要在审计里区分「老账号登录」与「新建账号」。让调用方自己去猜（例如比对时间戳）
 * 只会得到不一致的结论。
 *
 * @param accountId 账号 id（同一 platform + thirdAccount 永远得到同一个值）
 * @param created   本次是否新建
 */
public record AccountResolveReply(long accountId, boolean created) {
}
