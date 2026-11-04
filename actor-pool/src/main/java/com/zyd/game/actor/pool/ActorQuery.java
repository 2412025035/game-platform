package com.zyd.game.actor.pool;

/**
 * 查询型消息体。我让框架把 actor 实例注入进来并带回结果，业务不必自己持有实例引用。
 * <p>
 * 与无状态的 {@link ActorMessage} 对应；同一 actor 的 {@code apply} 由框架保证串行执行。
 * <p>
 * <b>注意</b>：不要返回 actor 自身或可变内部状态（会导致状态逃逸出串行保护），
 * 应返回不可变快照/DTO。框架会检测“返回值就是 actor 实例”这种明显错误并记录错误日志。
 *
 * @param <A> 该模块的业务 actor 类型
 * @param <R> 返回值类型
 */
@FunctionalInterface
public interface ActorQuery<A extends ManagedActor, R> {
    /**
     * 在 actor 自己的串行上下文中执行查询。我保证串行，所以读到的状态不会看到"改了一半"的中间态。
     *
     * @param actor 该 actorId 对应的业务 actor 实例（框架已保证初始化完成）
     * @return 查询结果（建议为不可变对象）
     */
    R apply(A actor);
}