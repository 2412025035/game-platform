package com.zyd.game.actor.pool;

import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/**
 * 测试专用的入口桥（只在 {@code src/test} 里存在）。我加它是为了让用例拿到包内可见的成员，
 * <h2>为什么需要它</h2>
 * 迁移过来的这批用例（原 {@code 上游基础框架工程} 的 {@code misc.actor} 包）与实现类同包，
 * 所以它们直接调用了三个<b>非公开</b>成员：
 * <ul>
 *   <li>{@link ModuleActorEntry#resolveMailboxConfig(String)} —— 包内可见，
 *       运行时通过 {@code this::resolveMailboxConfig} 把它注册成 {@link ActorMailboxConfigResolver}；</li>
 *   <li>{@link ModuleActorEntry#invokeCritical(ActorKey, Supplier)} —— {@code protected}；</li>
 *   <li>{@link StatefulModuleActorEntry#invokeActorCritical(ActorKey, ActorQuery)} —— {@code protected}。</li>
 * </ul>
 * 本模块把它们拆进了未导出的 {@code internal} 包，而用例要同时驱动 {@code internal} 里的
 * {@code ActorRuntime} / {@code ActorManager}，只能待在 {@code internal} 包 —— 于是拿不到上面三个成员
 * （跨包 + 非子类）。一个测试类只有一个 package，所以这里放一个<b>测试侧</b>的薄桥。
 * <h2>为什么不是把它们改成 public</h2>
 * {@code resolveMailboxConfig} 改成 public 等于把"邮箱配置怎么算"变成对外 API；
 * 两个 {@code invoke*} 是刻意的 {@code protected}（只有模块入口自己能发起关键调用）。
 * 为了测试放宽生产可见性，正是 {@code ActorPublicApiSurfaceTest} 要挡的那类改动。
 * <h2>边界</h2>
 * 无状态、不吞异常、不做线程切换：调用方拿到的是与生产路径完全相同的 future。
 */
public final class ActorEntryTestAccess {

	private ActorEntryTestAccess() {
	}

	/**
	 * 调 {@link ModuleActorEntry#resolveMailboxConfig(String)}。我转发它，而不是把生产方法改成 public。
	 */
	public static ActorMailboxConfig resolveMailboxConfig(ModuleActorEntry entry, String actorId) {
		return entry.resolveMailboxConfig(actorId);
	}

	/**
	 * 调 {@link ModuleActorEntry#invokeCritical(ActorKey, Supplier)}。我保留它的 protected 语义，只给测试开一条路。
	 */
	public static <T> CompletableFuture<T> invokeCritical(ModuleActorEntry entry, ActorKey actorKey,
	                                                     Supplier<T> action) {
		return entry.invokeCritical(actorKey, action);
	}

	/**
	 * 调 {@link StatefulModuleActorEntry#invokeActorCritical(ActorKey, ActorQuery)}。我同样只开测试这一条路，生产可见性一个字没放宽。
	 */
	public static <A extends ManagedActor, R> CompletableFuture<R> invokeActorCritical(
			StatefulModuleActorEntry<A> entry, ActorKey actorKey, ActorQuery<A, R> query) {
		return entry.invokeActorCritical(actorKey, query);
	}
}