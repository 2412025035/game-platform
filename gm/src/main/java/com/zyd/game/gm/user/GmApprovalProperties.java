package com.zyd.game.gm.user;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 审批参数（{@code gm.approval.*}）。
 *
 * @param defaultRequire 没有任何规则命中时是否要求审批。
 *                       <b>默认 true</b>：清单为空 = 全部审批，最保守；
 *                       配成 false 等于「没写规则的一律免审批」，只在明确知道自己在放宽时改。
 */
@ConfigurationProperties("gm.approval")
public record GmApprovalProperties(Boolean defaultRequire) {

    /** 未配置时的默认值。 */
    public static final boolean DEFAULT_REQUIRE = true;

    public boolean requireByDefault() {
        return defaultRequire == null ? DEFAULT_REQUIRE : defaultRequire;
    }
}
