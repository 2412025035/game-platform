package com.zyd.game.gm.user;

/**
 * 审批门禁拒绝推进时抛这个（HTTP 409，见 {@code GmItemCommandController}）。
 *
 * <p>它不是参数错误（400），也不是依赖不可用（503）：请求与系统都正常，
 * 只是「这条命令在当前审批状态下不允许派发」—— 要么审批还没做，要么审批的载荷与当前意图不一致。
 */
public class GmApprovalException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /** 审批记录里的载荷摘要与命令当前摘要不一致：审批后被改过。 */
    public static final String REASON_DIGEST_MISMATCH = "APPROVAL_DIGEST_MISMATCH";

    private final String reason;

    public GmApprovalException(String reason, String message) {
        super(message);
        this.reason = reason;
    }

    public String reason() {
        return reason;
    }
}
