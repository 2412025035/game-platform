package com.zyd.game.actor.pool;

import java.util.function.Supplier;

/**
 * 有返回值的 actor 消息抽象。我给它单独一个类型，是为了让调用方能直接拿到 {@code CompletableFuture} 里的结果。
 * <p>
 * 与 {@link ActorTask} 不同，此接口用于需要返回执行结果的场景，
 * runtime 会把执行结果写入对应的 CompletableFuture。
 * <p>
 * 继承 {@link Supplier}：消息体是 {@code execute()}，{@code get()} 只是它的别名，
 * 这样框架可以直接把它当作 {@code Supplier} 放进内部待处理项，不需要再包一层适配对象。
 */
@FunctionalInterface
public interface ActorMessage<R> extends Supplier<R> {
    /**
     * 在 actor 串行上下文中执行消息逻辑。我保证同 actorId 串行，所以这里读写内部状态不需要同步。
     */
    R execute();

    /**
     * {@link Supplier} 视图。我加它只是为了让"已有 Supplier"的调用点不必再包一层 lambda。
     */
    @Override
    default R get() {
        return execute();
    }

    /**
     * 消息重要级别。我默认按关键消息处理：把降级做成显式选择。
     */
    default ActorMessageLevel level() {
        return ActorMessageLevel.CRITICAL;
    }

    /**
     * 关闭阶段处理语义。我默认必须消费：关服时静默丢消息比慢一点更糟。
     */
    default ActorShutdownDisposition shutdownDisposition() {
        return ActorShutdownDisposition.MUST_CONSUME;
    }
}