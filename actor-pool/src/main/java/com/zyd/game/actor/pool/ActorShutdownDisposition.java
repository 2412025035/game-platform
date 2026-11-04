package com.zyd.game.actor.pool;

/**
 * 关闭阶段消息处理语义。我把它与"级别"分开：级别管优先级，可丢性只在这里定。
 * <p>
 * 与 {@link ActorMessageLevel} 分开：级别决定调度优先级，"可丢性"只在这里决定，
 * 避免出现"关键消息所以一定不丢"这类隐含推论。
 */
public enum ActorShutdownDisposition {
    /**
     * 关闭时必须尽量消费完成。我把它设成默认：有副作用的写操作丢掉就是丢状态。
     */
    MUST_CONSUME,
    /**
     * 关闭时允许直接丢弃。我只给可重算、可重推的通知类消息用这一档。
     */
    DISCARD_ON_SHUTDOWN;

    /**
     * 归一化：我把 {@code null} 视为 {@link #MUST_CONSUME} —— 语义缺失时宁可多消费一次。
     * <p>
     * 这里与级别相反，采取"保守默认"：语义缺失时宁可多消费一次，也不要在关闭时静默丢消息。
     */
    public static ActorShutdownDisposition normalize(ActorShutdownDisposition disposition) {
        return disposition == null ? MUST_CONSUME : disposition;
    }
}