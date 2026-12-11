package com.zyd.game.rpc.account;

/**
 * 实名应答。
 *
 * @param outcome 结果码
 * @param adult   是否成年：只在 {@link AuthIdCardOutcome#OK} 与
 *                {@link AuthIdCardOutcome#ALREADY_AUTHENTICATED} 时有意义；
 *                其它结果一律为 {@code false}，调用方必须按 outcome 判断，不要只看它。
 */
public record AuthIdCardReply(AuthIdCardOutcome outcome, boolean adult) {
}
