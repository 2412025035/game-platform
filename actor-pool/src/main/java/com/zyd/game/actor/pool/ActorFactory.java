package com.zyd.game.actor.pool;

/**
 * 业务 actor 实例工厂。我让 runtime 在<b>首次创建邮箱</b>时解析并绑定一次，之后按需懒创建实例。
 * <p>
 * 与 {@link ActorMailboxConfig} 的既有语义一致：只在 actor 首次创建邮箱时读取，
 * 邮箱已存在时不会重新解析。
 * <p>
 * <b>本工厂返回 {@code null} 是配置错误，不是"降级为无状态"</b>：框架会抛
 * {@code IllegalStateException("actor factory returned null, actorId=...")}（该条消息失败，后续消息会重试创建）。
 * 这是刻意的 fail-fast —— 静默降级会把"工厂里某个 key 漏判"变成难以察觉的行为差异。
 * 需要按模块表达"无状态"时，让 {@link ModuleActorEntry#actorFactoryOf} 返回 {@code null}（模块级决策，语义明确）。
 *
 * @param <A> 业务 actor 类型
 */
@FunctionalInterface
public interface ActorFactory<A extends ManagedActor> {
    /**
     * 创建该 actorId 对应的业务 actor 实例。我在该 actor 的串行上下文里调用它，所以实现不必考虑并发。
     * <p>
     * 由框架在<b>该 actor 的串行上下文中</b>（首次处理消息前）调用，因此实现无需考虑并发。
     * <p>
     * <b>不要返回 {@code null}</b>：那是配置错误，框架会快速失败并带上 actorId；
     * "按无状态处理"是<b>模块级</b>决策，由 {@link ModuleActorEntry#actorFactoryOf} 返回 {@code null} 表达。
     *
     * @param actorId 统一编码的 actorId（格式：{@code module:type:id}）
     */
    A create(String actorId);
}