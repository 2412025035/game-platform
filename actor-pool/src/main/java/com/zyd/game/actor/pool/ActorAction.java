package com.zyd.game.actor.pool;

/**
 * 操作型消息体。我让框架把 actor 实例注入进来，业务只写"对 actor 做什么"，不必自己查实例。
 * <p>
 * 与无状态的 {@link ActorTask} 对应；同一 actor 的 {@code run} 由框架保证串行执行。
 *
 * @param <A> 该模块的业务 actor 类型
 */
@FunctionalInterface
public interface ActorAction<A extends ManagedActor> {
    /**
     * 在 actor 自己的串行上下文中执行操作。我保证它串行，所以这里可以直接改内部属性、不用加锁。
     *
     * @param actor 该 actorId 对应的业务 actor 实例（框架已保证初始化完成）
     */
    void run(A actor);
}