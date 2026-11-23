package com.zyd.game.base.util;

/**
 * 数字解析的<b>容错口径</b>：把「解析失败返回默认值」与「解析失败抛异常」分开写清楚。
 *
 * <p><b>为什么需要它</b>：登录参数（{@code userid|ip|timestamp}）来自 web 侧的字符串，
 * 脏数据不该让整个登录链路抛异常 —— 但也不该悄悄变成 0 后被当成合法 userId。
 * 旧实现用 {@code NumberUtils.toLong}（失败返回 0）；本类保留同一口径并<b>在名字里写出来</b>
 * （{@code toLongOrZero}），让调用点必须显式选择。
 *
 * <p><b>并发</b>：纯静态函数，无状态。
 */
public final class Numbers {

    private Numbers() {
    }

    /**
     * 解析 {@code long}；{@code null}、空串、非法格式一律返回 {@code 0}。
     *
     * <p>不做 trim（与 {@code Long.parseLong} 一致）：带空格的配置值应当被上游先 trim，
     * 而不是在这里被悄悄接受。
     */
    public static long toLongOrZero(String text) {
        if (text == null) {
            return 0L;
        }
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException e) {
            return 0L;
        }
    }
}
