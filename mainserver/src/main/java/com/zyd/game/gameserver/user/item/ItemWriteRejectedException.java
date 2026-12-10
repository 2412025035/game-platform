package com.zyd.game.gameserver.user.item;

/**
 * <b>写闸门在「归属」这一层拒绝了写入</b>：确定没有执行，且原因不是「用户不在线」。
 *
 * <p><b>与 {@link ItemWriteUnknownException} 的区别是处置方向</b>：
 * <ul>
 *   <li>本异常 = 确定没写。{@code MIGRATING} 可以等切主完成后按原 {@code commandId} 重试；
 *       {@code NOT_OWNER} 要先改路由/等切主，重试原命令不会变好；</li>
 *   <li>{@link ItemWriteUnknownException} = 可能已经写了，必须按原 {@code commandId} 重查。</li>
 * </ul>
 *
 * <p><b>为什么不用布尔返回值</b>：两种拒绝的调用方动作相反（一个可重试、一个不可），
 * 折成一个 {@code false} 会让 GM 把「等一会儿再发」和「去另一台服发」混在一起。
 *
 * <p><b>并发</b>：异常对象不可变。
 */
public final class ItemWriteRejectedException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /** 单元正在排空/切换：等切主完成后按原 {@code commandId} 重试。 */
    public static final String REASON_MIGRATING = "MIGRATING";

    /** 单元不由本进程持有：不要重试原命令，先修路由/等切主。 */
    public static final String REASON_NOT_OWNER = "NOT_OWNER";

    private final String reason;

    public ItemWriteRejectedException(String reason, String message) {
        super(message);
        if (reason == null || reason.isBlank()) {
            throw new IllegalArgumentException("拒绝必须带原因码：调用方据此决定是重试还是改路由");
        }
        this.reason = reason;
    }

    /** 机器可读原因码（{@code MIGRATING} / {@code NOT_OWNER}）。 */
    public String reason() {
        return reason;
    }
}
