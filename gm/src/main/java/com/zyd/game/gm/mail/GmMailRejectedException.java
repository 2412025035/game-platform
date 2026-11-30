package com.zyd.game.gm.mail;

/**
 * 邮件业务拒绝（<b>不是</b> 400、也不是 403）。
 *
 * <p>三种典型场景：邮箱已满、该类型不可撤回、已领取不可撤回。
 * 共同点是「请求本身合法、权限也够，但当前状态不允许」——
 * 用 409（Conflict）表达，客户端据此提示，而不是去改请求或改授权。
 *
 * <p><b>并发</b>：不可变。
 */
public class GmMailRejectedException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /** 邮箱未领取数已达上限。 */
    public static final String REASON_MAILBOX_FULL = "MAILBOX_FULL";

    /** 该类型不允许撤回（系统公告：撤回公告等于篡改）。 */
    public static final String REASON_TYPE_NOT_WITHDRAWABLE = "TYPE_NOT_WITHDRAWABLE";

    /** 已领取的邮件不能撤回（撤回已领取 = 扣款，是另一条命令）。 */
    public static final String REASON_ALREADY_CLAIMED = "ALREADY_CLAIMED";

    private final String reasonCode;

    public GmMailRejectedException(String reasonCode, String message) {
        super(message);
        this.reasonCode = reasonCode;
    }

    /** 机器可读原因码。 */
    public String reasonCode() {
        return reasonCode;
    }
}
