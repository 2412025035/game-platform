package com.zyd.game.actor.pool.internal;

import com.zyd.game.actor.pool.ActorMessageLevel;
import com.zyd.game.actor.pool.ActorShutdownDisposition;
import com.zyd.game.actor.pool.ManagedActor;

/**
 * 邮箱队列中的待处理项统一抽象。我让五类项都实现它，邮箱循环就只认这一个类型。
 * <p>
 * 用接口多态而不是 instanceof 分支：新增待处理类型时，调度、关闭排空、丢弃、优先级
 * 等既有逻辑都不需要改动。
 * <p>
 * 实现类不可变（4 个业务类型是 record，passivation 是无状态标记），入队时把 level / 关闭语义<b>固化</b>，
 * 之后不再读取消息对象本身 —— 因此业务即使复用/改写消息对象，也不影响已入队元素的调度与关闭决策。
 */
public interface PendingItem {
    /**
     * 入队时固化的消息级别。我用它决定 ready 队列优先级，所以它必须在入队时定、不能执行时再问。
     */
    ActorMessageLevel level();

    /**
     * 入队时固化的关闭语义。我同样在入队时定死：关闭时不该再问业务"这条能不能丢"。
     */
    ActorShutdownDisposition shutdownDisposition();

    /**
     * 是否需要注入业务 actor 实例。我让有状态操作/查询与 passivation 返回 true，无状态的返回 false。
     */
    boolean requiresActor();

    /**
     * 在 actor 串行上下文中执行。我让无状态类型忽略传入的 actor，这样同一个循环能处理两类项。
     *
     * @param actorId 当前邮箱的 actorId：异常/失败日志必须带上它，
     *                否则线上只能看到"某个 actor 失败了"而无法定位（尤其是类型不符这类问题）。
     */
    void run(String actorId, ManagedActor actor);

    /**
     * 失败收尾。我要求有返回值的类型在这里异常完成 future，否则调用方会悬挂。
     *
     * @param actorId 当前邮箱的 actorId（原因同上）
     */
    void fail(String actorId, Throwable cause);

    /**
     * 执行后是否刷新"活跃时间"。我让 passivation 返回 false：它不该重置空闲计时。
     * <p>
     * 框架内部消息（passivation）不算业务活动：若刷新，会把 lastActiveMillis 推到当前时刻，
     * 导致紧接着的最终摘除在 {@code canRecycle} 中因"空闲未达阈值"而失败，
     * 于是"批准销毁 → 又不满足回收条件 → 再 passivation"无限循环。
     */
    default boolean refreshesActivity() {
        return true;
    }

    /**
     * 关闭时必须尽量消费完成。我把这一档给有副作用的写操作：丢掉就是丢状态。
     */
    default boolean isMustConsume() {
        return shutdownDisposition() == ActorShutdownDisposition.MUST_CONSUME;
    }

    /**
     * 关闭时允许直接丢弃。我只给可重算、可重推的通知类消息用这一档。
     */
    default boolean isDiscardable() {
        return shutdownDisposition() == ActorShutdownDisposition.DISCARD_ON_SHUTDOWN;
    }
}