package com.zyd.game.gm.configparam;

/**
 * <b>该键不允许 GM 热改</b>（HTTP 403）。
 *
 * <p>触发条件：键不在 {@code gm.params.hotfix-keys} 白名单里。后果：写请求被拒，
 * 但<b>读</b>不受影响 —— 看得到、改不了是正常状态，不是权限错误。
 *
 * <p>为什么单独一个异常而不是 {@link IllegalArgumentException}：两者对使用者的含义不同。
 * 「参数非法」是「你填错了」；「不允许热改」是「这个键归导出流程管，要改就得发版」——
 * 后者要做的事完全不同，混成一个 400 会让人反复改请求体。
 */
public class HotfixNotAllowedException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final String key;

    public HotfixNotAllowedException(String key, java.util.List<String> allowedKeys) {
        super("键 " + key + " 不在热改白名单里：它由导出流程管理，要改就得走导出并发布（"
                + "当前允许热改的键：" + (allowedKeys.isEmpty() ? "无（gm.params.hotfix-keys 未配置）" : allowedKeys) + "）");
        this.key = key;
    }

    /** 被拒的键（{@code 表.键}）。 */
    public String key() {
        return key;
    }
}
