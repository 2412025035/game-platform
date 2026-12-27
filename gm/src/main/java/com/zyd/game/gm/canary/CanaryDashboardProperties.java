package com.zyd.game.gm.canary;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 灰度观测看板配置（{@code gm.canary.*}）。
 *
 * <p>所有地址缺省为空：未配置时看板仍可打开，对应数据源显示「未配置 / 不可用」，
 * 而不是整页 500（S1 §3.3 缺源降级）。
 *
 * @param loginMetricsUrl   loginserver 的 {@code GET /internal/metrics/groups} 地址
 * @param loginRollbackUrl  loginserver 的 {@code POST /internal/canary/rollback} 地址
 * @param journalRoot       回滚审计流水目录（缺省复用 gm.asset-release.root；都没有则登录回滚拒绝执行）
 * @param timeoutMs         拉取指标/调用回滚的 HTTP 超时（毫秒，默认 2000）
 * @param prometheusUrl     Prometheus 根地址（如 {@code http://127.0.0.1:9090}），用于 M3 服务端
 *                          {@code release_group} 维度统计；未配置时看板该区块降级显示「未配置」
 */
@ConfigurationProperties(prefix = "gm.canary")
public record CanaryDashboardProperties(String loginMetricsUrl, String loginRollbackUrl, String journalRoot,
                                        int timeoutMs, String prometheusUrl) {

    public static final int DEFAULT_TIMEOUT_MS = 2_000;

    public CanaryDashboardProperties {
        loginMetricsUrl = trim(loginMetricsUrl);
        loginRollbackUrl = trim(loginRollbackUrl);
        journalRoot = trim(journalRoot);
        prometheusUrl = trim(prometheusUrl);
        if (timeoutMs <= 0) {
            timeoutMs = DEFAULT_TIMEOUT_MS;
        }
    }

    public static CanaryDashboardProperties defaults() {
        return new CanaryDashboardProperties("", "", "", DEFAULT_TIMEOUT_MS, "");
    }

    private static String trim(String value) {
        return value == null ? "" : value.trim();
    }
}
