package com.zyd.game.gm.user;

/**
 * 拿不到快照时抛这个：携带机器可读的原因码，供控制层映射成 HTTP 状态。
 *
 * <p><b>为什么要有原因码而不只是消息</b>：调用方（页面、脚本、运维）需要区分
 * 「这个部署没连对端」与「对端连不上」与「对端拒绝」—— 三者要修的东西完全不同。
 * 只有一句人读的消息时，这些区别只能靠正则去抠字符串。
 *
 * <p><b>为什么不是 {@code RuntimeException} 的任意子类</b>：控制器要按它统一回
 * {@code 503}（而不是 500）—— 这是「依赖不可用」，不是「GM 自己出错」。
 * 回 500 会让人去查 GM 的日志，而问题在对端或配置里。
 */
public class UserItemUnavailableException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /** 本进程没配对端地址：部署问题，不是网络问题。 */
    public static final String REASON_NOT_CONFIGURED = "ITEM_PEER_NOT_CONFIGURED";

    /** 对端连不上 / 超时：需要看对端是否存活、防火墙与端口。 */
    public static final String REASON_UNREACHABLE = "ITEM_PEER_UNREACHABLE";

    /** 对端明确拒绝（例如它没配物品库、口令不对）：需要看对端的配置。 */
    public static final String REASON_REJECTED = "ITEM_PEER_REJECTED";

    private final String reason;

    public UserItemUnavailableException(String reason, String message, Throwable cause) {
        super(message, cause);
        this.reason = reason;
    }

    public String reason() {
        return reason;
    }
}
