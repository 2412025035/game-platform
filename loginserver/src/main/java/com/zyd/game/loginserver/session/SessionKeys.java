package com.zyd.game.loginserver.session;

/**
 * 会话存储使用的 Redis 键：<b>与游戏服逐字节一致</b>的线上契约。
 *
 * <p><b>为什么不能自己另起一套键名</b>：游戏服登录时读的就是 {@code si_%s} 与
 * {@code sloc_%s} / {@code sploc_%s}（见 mainserver 的 {@code RedisKeys.SessionNode} 与
 * {@code SessionHelper}）。网关写一套新名字，表现是「网关说签发成功、游戏服说会话不存在」，
 * 而两边都不报错。
 *
 * <p><b>为什么前缀在这里再写一遍</b>：{@code RedisKeys} 在 mainserver 模块里，而本模块
 * <b>不允许依赖 mainserver</b>（不得引用 User / Session / 单例）。所以这里保留同样的格式串，
 * 并由用例与 archive/plans/done/login-gateway-plan.md 一起守住「两处一致」；节点名引用 misc 的
 * {@code RedisNames.SESSION}，不复制。
 */
final class SessionKeys {

    /** 会话凭证：{@code si_{userId}} → token。游戏服的 {@code SessionHelper#getUserSessionId} 读它。 */
    static final String SESSION_ID_PREFIX = "si_%s";

    /** 当前登录位置：{@code sloc_{userId}} → {@code zoneUnitId_zoneId_hostPort}。 */
    static final String SESSION_LOCATION_PREFIX = "sloc_%s";

    /** 上一次登录位置：{@code sploc_{userId}}，值与 {@link #SESSION_LOCATION_PREFIX} 相同。 */
    static final String SESSION_PRE_LOCATION_PREFIX = "sploc_%s";

    /** token → 会话事实的索引（本网关新增；只用于查询与撤销，不改动上面三个键的语义）。 */
    static final String TOKEN_PREFIX = "st_%s";

    private SessionKeys() {
    }

    static String of(String format, Object... args) {
        return String.format(format, args);
    }
}
