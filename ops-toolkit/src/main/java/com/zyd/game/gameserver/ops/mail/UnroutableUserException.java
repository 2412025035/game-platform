package com.zyd.game.gameserver.ops.mail;

/**
 * <b>玩家 id 解不出区号</b>：这封邮件重试多少次都不会变好，只能永久失败。
 *
 * <p>与「资源库里查不到区服」区分开：后者可以靠补配置修好，属于可重试；
 * 而 {@code userId} 本身不是 {@code originZoneId * 10_000_000 + seq} 的形态，
 * 说明写入方给了一个永远落不了库的收件人（例如外部系统的裸 id）。
 *
 * <p><b>并发</b>：异常不可变。
 */
final class UnroutableUserException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final long userId;

    UnroutableUserException(long userId, Throwable cause) {
        super("玩家 id 不是合法的十进制区号编码，无法路由到玩家分片：userId=" + userId
                + "（原因：" + cause.getMessage() + "）", cause);
        this.userId = userId;
    }

    long userId() {
        return userId;
    }
}
