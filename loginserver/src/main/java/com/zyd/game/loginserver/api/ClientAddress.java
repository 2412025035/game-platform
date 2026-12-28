package com.zyd.game.loginserver.api;

import jakarta.servlet.http.HttpServletRequest;

/**
 * 客户端地址解析（限流与审计的唯一来源）。
 *
 * <p><b>为什么不无条件读 {@code X-Forwarded-For}</b>：那是客户端可伪造的请求头。
 * 网关直接暴露在公网时信它，等于让攻击者用一个头就绕过按地址限流，
 * 审计日志里也会记下假地址。只有在网关<b>确实</b>位于受信反向代理之后
 * （{@code login.rateLimit.trustForwardedFor=true}）时才读。
 *
 * <p><b>取最左侧还是最右侧</b>：{@code X-Forwarded-For} 是「客户端, 代理1, 代理2」。
 * 受信代理会把自己看到的上游地址<b>追加</b>在右边，所以最左侧是客户端原始值，
 * 但它同样可伪造；我们只在「受信代理已覆盖/清洗」的部署前提下使用，
 * 并明确记录这个前提（见 archive/plans/done/login-gateway-plan.md §5.4）。
 */
final class ClientAddress {

    private ClientAddress() {
    }

    /**
     * @param request            当前请求
     * @param trustForwardedFor  是否信任 {@code X-Forwarded-For}
     * @return 客户端地址；取不到时 {@code unknown}
     */
    static String resolve(HttpServletRequest request, boolean trustForwardedFor) {
        if (request == null) {
            return "unknown";
        }
        if (trustForwardedFor) {
            String forwarded = request.getHeader("X-Forwarded-For");
            if (forwarded != null && !forwarded.isBlank()) {
                String first = forwarded.split(",")[0].trim();
                if (!first.isEmpty()) {
                    return first;
                }
            }
        }
        String remote = request.getRemoteAddr();
        return remote == null || remote.isBlank() ? "unknown" : remote;
    }
}
