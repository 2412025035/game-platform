package com.zyd.game.actor.pool;

/**
 * 无返回值的 actor 任务抽象。我给它单独一个接口，是为了让"只要副作用"的提交点不必写 {@code return null}。
 * <p>
 * 适用于只关心副作用、不需要拿回结果的提交场景。
 * <p>
 * 继承 {@link Runnable}：任务体本身就是 {@code run()}，因此框架可以直接把它放进内部待处理项，
 * 不需要再包一层适配对象（每次提交少一次分配与一层间接）。
 */
@FunctionalInterface
public interface ActorTask extends Runnable {
    /**
     * 在 actor 串行上下文中执行无返回值任务。我保证同 actorId 串行，业务不必自己加锁。
     */
    @Override
    void run();

    /**
     * 任务重要级别。我默认按关键任务处理：把"降级"做成显式选择，而不是默认行为。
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