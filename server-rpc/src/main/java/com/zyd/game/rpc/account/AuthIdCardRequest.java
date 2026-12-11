package com.zyd.game.rpc.account;

/**
 * 实名请求：{@code account.authIdCard}。
 *
 * <p><b>为什么带 accountId 而不是 userId</b>：实名发生在选服之前，此时还没有 userId；
 * 身份证属于账号（{@code accountidcard} 的主键是 AccountId），用户行在下次登录时
 * 从账号表同步。
 *
 * <p><b>敏感数据</b>：姓名与身份证只走互调通道，两端都不得写日志、不得回显。
 *
 * @param accountId 账号 id
 * @param name      真实姓名
 * @param idCard    身份证号
 */
public record AuthIdCardRequest(long accountId, String name, String idCard) {

    /** {@code name} 的 UTF-8 字节上限（与 {@code AddictionConst.MAX_REAL_NAME_LENGTH} 一致）。 */
    public static final int MAX_NAME_BYTES = 30 * 4;

    /** {@code idCard} 的 UTF-8 字节上限（18 位号码，留足余量）。 */
    public static final int MAX_ID_CARD_BYTES = 64;
}
