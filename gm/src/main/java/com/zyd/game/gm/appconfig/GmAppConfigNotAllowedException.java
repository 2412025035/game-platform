package com.zyd.game.gm.appconfig;

import java.util.List;

/**
 * <b>这个键不允许 GM 改</b>（HTTP 403）。
 *
 * <p>用 403 而不是 400：请求本身没错，是<b>这个键不该由 GM 改</b>（它由导出流程管，
 * 或者根本不该进 {@code app_config}）。页面据此显示「该键由导出管，要改就得发版」。
 */
public class GmAppConfigNotAllowedException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public GmAppConfigNotAllowedException(String key, List<String> allowed) {
        super("键 " + key + " 不在可改白名单里（gm.app-config.writable-keys）；"
                + "当前允许：" + (allowed.isEmpty() ? "（空 = 一个都不许改）" : allowed));
    }
}
