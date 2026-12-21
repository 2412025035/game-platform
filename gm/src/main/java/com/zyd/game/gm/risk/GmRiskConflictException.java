package com.zyd.game.gm.risk;

/**
 * 风控审核的业务冲突（映射到 HTTP 409）。
 *
 * <p>{@link #reason()} 是机器可读的结论码，页面按它决定提示什么；
 * message 是人读说明。
 */
public class GmRiskConflictException extends RuntimeException {

    private final String reason;

    public GmRiskConflictException(String reason, String message) {
        super(message);
        this.reason = reason;
    }

    public String reason() {
        return reason;
    }
}
