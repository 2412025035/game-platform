package com.zyd.game.actor.pool;

import com.zyd.game.actor.pool.internal.ActorManager;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;

/**
 * 有状态 actor 的模块入口模板。我把"actor 类型 + 额度 + 档位"收在入口类里，业务只暴露静态方法。
 * <p>
 * 与无状态的 {@link ModuleActorEntry} 相比，本类把 actor 实例的类型固定为 {@code A}，
 * 业务侧只需要实现两件事：
 * <ol>
 *   <li>{@link #createActor(ActorKey)}：按 actorId 创建业务 actor 实例（内部属性写在这里）；</li>
 *   <li>在 {@link ManagedActor} 子类里按需重写 {@code onPassivate}/{@code onDestroy} 决定状态可丢性。</li>
 * </ol>
 * <p>
 * 框架保证：同一个 actorId 的 {@code createActor} 只会成功创建一次（懒创建 + 串行执行保障），
 * 且所有操作/查询都在该 actor 的串行上下文中执行，业务改内部属性无需加锁。
 * <p>
 * <b>失败形态</b>：与 {@link ModuleActorEntry} 相同 —— {@code submitActor*} 在邮箱满 / runtime 已关闭时
 * <b>同步抛</b> {@link java.util.concurrent.RejectedExecutionException}；
 * {@code invokeActor*} 返回<b>已失败</b>的 future（消息体异常同样兑现到 future）。
 *
 * @param <A> 该模块的业务 actor 类型
 */
public abstract class StatefulModuleActorEntry<A extends ManagedActor> extends ModuleActorEntry {

    /**
     * 该模块业务 actor 的类型令牌。我用它做创建期校验：工厂返回错类型时当场失败，而不是等到消息处理。
     * <p>
     * 存在的意义：泛型在运行期被擦除，框架只能靠"同一 module 只有一个入口类"来保证注入实例的类型。
     * 有了令牌，工厂产出的实例会在<b>创建时</b>就校验类型，把"信任"变成"运行期检查 + 可定位的报错"。
     */
    private final Class<A> actorType;

    /**
     * 使用全局 runtime 档位创建入口。我给这个重载，是因为绝大多数模块不需要独占一档。
     *
     * @param actorType 该模块唯一的业务 actor 类型（例如 {@code SwornTeamActor.class}）
     */
    protected StatefulModuleActorEntry(String module, Class<A> actorType, int maxConcurrentTasks) {
        super(module, maxConcurrentTasks);
        this.actorType = requireActorType(actorType);
    }

    /**
     * 指定 runtime 档位创建入口。我给热点模块这个重载，让它们独占一档、不跟全局抢窗口。
     *
     * @param actorType          该模块唯一的业务 actor 类型（例如 {@code SwornTeamActor.class}）
     * @param maxConcurrentTasks 模块并发额度，必须 &gt;= 1；额度逐字生效，超预算（同一档位 Σ额度 &gt; 窗口）会在登记期失败。
     */
    protected StatefulModuleActorEntry(String module, ActorRuntimeProfile runtimeProfile, Class<A> actorType,
                                       int maxConcurrentTasks) {
        super(module, runtimeProfile, maxConcurrentTasks);
        this.actorType = requireActorType(actorType);
    }

    private static <A extends ManagedActor> Class<A> requireActorType(Class<A> actorType) {
        if (actorType == null) {
            throw new IllegalArgumentException("actorType must not be null（有状态入口必须声明唯一的 actor 类型）");
        }
        return actorType;
    }

    /**
     * 创建该 actorId 对应的业务 actor 实例。我在串行上下文里调用它，所以实现不必考虑并发。
     * <p>
     * 由框架在 actor 的串行上下文中、首次处理消息前调用一次（{@code onCreate} 失败则该消息失败、下条消息重试创建）。
     * <p>
     * <b>不要返回 {@code null}</b>：那表示"工厂配置错误"，框架会快速失败并记录 actorId
     * （返回 {@code null} 不是"按无状态处理"——按无状态处理是<b>模块级</b>决策，由
     * {@link ModuleActorEntry#actorFactoryOf} 返回 {@code null} 表达）。
     */
    protected abstract A createActor(ActorKey actorKey);

    /**
     * 绑定业务 actor 工厂。我把 {@link #createActor(ActorKey)} 适配成 runtime 要的字符串版工厂，
     * 并<b>在创建时校验实例类型</b>（见 {@link #actorType}）。
     */
    @Override
    protected final ActorFactory<?> actorFactoryOf(ActorKey actorKey) {
        return actorId -> {
            A created = createActor(actorKey);
            if (created == null) {
                return null;
            }
            if (!actorType.isInstance(created)) {
                throw new IllegalStateException(
                        "actor factory produced wrong type: actorId=" + actorId
                                + ", module expects=" + actorType.getName()
                                + ", actual=" + created.getClass().getName()
                                + "; 一个 module 只能有一个入口类与一种 actor 类型");
            }
            return created;
        };
    }

    /**
     * 提交操作消息。级别我交给 {@link #defaultMessageLevel(ActorKey)} 决定，子类可按 actor 覆盖。
     */
    protected final void submitActor(ActorKey actorKey, ActorAction<A> action) {
        ActorMessageLevel level = defaultMessageLevel(actorKey);
        submitActorByPolicy(actorKey, action, level, defaultShutdownDisposition(actorKey, level));
    }

    /**
     * 提交关键操作消息。我单列这个方法，是为了让"这条不能降级"在调用点就看得出来。
     */
    protected final void submitActorCritical(ActorKey actorKey, ActorAction<A> action) {
        submitActorByPolicy(actorKey, action, ActorMessageLevel.CRITICAL, criticalShutdownDisposition(actorKey));
    }

    /**
     * 提交非关键操作消息。我用它让通知类操作让出调度优先级。
     */
    protected final void submitActorNonCritical(ActorKey actorKey, ActorAction<A> action) {
        submitActorByPolicy(actorKey, action, ActorMessageLevel.NON_CRITICAL, nonCriticalShutdownDisposition(actorKey));
    }

    /**
     * 提交"关闭时可丢弃"的非关键操作消息。我要求调用方显式选它：可丢是业务决定，不是框架默认。
     */
    protected final void submitActorDroppable(ActorKey actorKey, ActorAction<A> action) {
        submitActorByPolicy(
                actorKey,
                action,
                ActorMessageLevel.NON_CRITICAL,
                ActorShutdownDisposition.DISCARD_ON_SHUTDOWN
        );
    }

    /**
     * 发起关键查询。我要求有返回值也走"关键"：查询结果缺失往往比慢更糟。
     * <p>
     * 返回的 future 由 actor 串行上下文中的查询执行结果兑现；业务不得返回 actor 自身。
     */
    protected final <R> CompletableFuture<R> invokeActorCritical(ActorKey actorKey, ActorQuery<A, R> query) {
        return invokeActorByPolicy(actorKey, query, ActorMessageLevel.CRITICAL, criticalShutdownDisposition(actorKey));
    }

    /**
     * 发起非关键查询。我给可降级的查询留这条路：超时后丢弃不会伤业务。
     */
    protected final <R> CompletableFuture<R> invokeActorNonCritical(ActorKey actorKey, ActorQuery<A, R> query) {
        return invokeActorByPolicy(
                actorKey,
                query,
                ActorMessageLevel.NON_CRITICAL,
                nonCriticalShutdownDisposition(actorKey)
        );
    }

    private void submitActorByPolicy(
            ActorKey actorKey,
            ActorAction<A> action,
            ActorMessageLevel level,
            ActorShutdownDisposition shutdownDisposition
    ) {
        Objects.requireNonNull(action, "action must not be null");
        ActorManager.INSTANCE.submitActorAction(actorKey, bridgeAction(action), level, shutdownDisposition);
    }

    private <R> CompletableFuture<R> invokeActorByPolicy(
            ActorKey actorKey,
            ActorQuery<A, R> query,
            ActorMessageLevel level,
            ActorShutdownDisposition shutdownDisposition
    ) {
        Objects.requireNonNull(query, "query must not be null");
        return ActorManager.INSTANCE.submitActorQuery(actorKey, bridgeQuery(query), level, shutdownDisposition);
    }

    /**
     * 把 {@code ActorAction<A>} 收敛成框架内部用的 {@code ActorAction<ManagedActor>}。我在这里做类型桥接，
     * <p>
     * 泛型在运行期被擦除，桥接这一步必然有一次收窄。这里用 {@link Class#cast} 而不是裸强转：
     * 万一失配，得到的是立刻可定位的 {@link ClassCastException}（含期望/实际类型，日志里还会带 actorId），
     * 而不是一个没有上下文的错误。安全性由两处<b>已被检查</b>的前提保证：
     * <ol>
     *   <li>同一 module 只能有一个入口类（{@code ActorManager#registerModule} 校验，避免工厂被换掉）；</li>
     *   <li>工厂产出的实例在创建时已按 {@link #actorType} 校验类型。</li>
     * </ol>
     * 调用方传入错误类型的 action/query 仍会在编译期被拒绝。
     */
    private ActorAction<ManagedActor> bridgeAction(ActorAction<A> action) {
        return actor -> action.run(actorType.cast(actor));
    }

    /**
     * 把 {@code ActorQuery<A, R>} 收敛成框架内部用的 {@code ActorQuery<ManagedActor, R>}。我在这里做类型桥接，安全性同上：
     * 安全性同 {@link #bridgeAction(ActorAction)}。
     */
    private <R> ActorQuery<ManagedActor, R> bridgeQuery(ActorQuery<A, R> query) {
        return actor -> query.apply(actorType.cast(actor));
    }
}
