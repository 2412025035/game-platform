package com.zyd.game.gm.risk;

/**
 * 风控审核台不可用（映射到 HTTP 503）。
 *
 * <p>出现场景：管理库连接池未配置、{@code gm.risk.enabled=false}、
 * 登录拒绝镜像的 Redis 未配置而请求需要下发。
 */
public class GmRiskUnavailableException extends RuntimeException {

    private final String reason;

    public GmRiskUnavailableException(String reason, String message) {
        super(message);
        this.reason = reason;
    }

    public String reason() {
        return reason;
    }
}
