package com.zyd.game.paymentserver.api;

import jakarta.servlet.http.HttpServletRequest;

/**
 * 客户端地址解析：只有显式信任反向代理时才读 {@code X-Forwarded-For}。
 *
 * <p><b>为什么默认不读</b>：头是客户端可以随便写的；默认读它等于让限流与审计记到伪造的地址上。
 * 与 {@code loginserver.api.ClientAddress} 同一口径。
 */
public final class ClientAddress {

    private ClientAddress() {
    }

    /**
     * @param request           请求
     * @param trustForwardedFor 是否信任 {@code X-Forwarded-For}（只在受信代理之后才可打开）
     * @return 客户端地址；取不到时返回 {@code unknown}
     */
    public static String of(HttpServletRequest request, boolean trustForwardedFor) {
        if (trustForwardedFor) {
            String forwarded = request.getHeader("X-Forwarded-For");
            if (forwarded != null && !forwarded.isBlank()) {
                // 第一个是最初的客户端；后面的可能是代理。
                int comma = forwarded.indexOf(',');
                String first = comma < 0 ? forwarded : forwarded.substring(0, comma);
                if (!first.isBlank()) {
                    return first.trim();
                }
            }
        }
        String remote = request.getRemoteAddr();
        return remote == null || remote.isBlank() ? "unknown" : remote;
    }
}
