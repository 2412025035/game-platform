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

    /**
     * 对端<b>执行时抛了异常</b>（{@code PeerStatus.FAILED}）：请求已经到达，可能已经执行。
     *
     * <p><b>为什么不能并进 {@link #REASON_REJECTED}</b>：那个原因码的含义是「确定没执行」，
     * 而上游对「确定没执行」的动作是「归档 + 换新命令重发」。把执行失败说成没执行，
     * 同一笔奖励就会发两次。这里必须走「未定案」：按原 {@code commandId} 重查。
     */
    public static final String REASON_PEER_FAILED = "ITEM_PEER_FAILED";

    /**
     * 本进程没有可用的<b>管理库</b>（{@code gm.audit.jdbc.url} 缺失，或 {@code gm_item_command}
     * 建表没跑）：这是「受理意图无处落盘」，必须拒绝发放 —— 发出去的东西无法追溯。
     */
    public static final String REASON_STORE_NOT_CONFIGURED = "ITEM_COMMAND_STORE_NOT_CONFIGURED";

    private final String reason;

    public UserItemUnavailableException(String reason, String message, Throwable cause) {
        super(message, cause);
        this.reason = reason;
    }

    public String reason() {
        return reason;
    }
}
