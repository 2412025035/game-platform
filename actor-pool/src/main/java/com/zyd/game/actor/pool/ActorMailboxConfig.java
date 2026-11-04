package com.zyd.game.actor.pool;

import com.zyd.game.actor.pool.internal.ModulePermitGate;

/**
 * mailbox 创建参数快照。我把这四样打包成一个不可变值：邮箱创建时只读一次，之后不再变。
 * <p>
 * 由 {@link ActorMailboxConfigResolver} 在 actor <b>首次创建邮箱</b>时提供一次；邮箱已存在时该快照被忽略，
 * 后续提交不会调整既有邮箱的策略与容量（策略在邮箱生命周期内不变，活跃时间戳的维护方式也据此预计算）。
 *
 * @param lifecyclePolicy 该 actor 的生命周期策略；<b>null = 未指定</b>：
 *                        此时由 runtime 回退到档位默认策略（{@code actor_runtime.xml} 的 {@code lifecycle}）。
 *                        业务要按 actor 定制就覆写
 *                        {@code ModuleActorEntry#mailboxLifecyclePolicyOf(ActorKey)}。
 * @param mailboxCapacity 期望的邮箱容量；&lt;= 0 表示使用 runtime 默认容量
 * @param modulePermit    模块级并发许可；为 null 表示不做模块级限流
 * @param actorFactory    业务 actor 工厂；为 null 表示该模块使用无状态 actor（回收时不做 passivation，零开销）
 */
public record ActorMailboxConfig(
        ActorLifecyclePolicy lifecyclePolicy,
        int mailboxCapacity,
        ModulePermitGate modulePermit,
        ActorFactory<?> actorFactory
) {
    /**
     * 缺省配置。我让它走 runtime 默认策略与默认容量、不限流、无状态 —— 也就是"什么都不配"时该有的样子。
     */
    public static final ActorMailboxConfig DEFAULT = new ActorMailboxConfig(null, -1, null, null);
}