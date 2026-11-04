package com.zyd.game.engine.api.core;

import java.util.concurrent.atomic.AtomicBoolean;

import com.zyd.game.engine.api.log.EngineLogger;

/**
 * 命令模式抽象基类，用于管理组件的启动(execute)和关闭(rollback)生命周期。
 * <p>
 * 我在这条基线上钉住四条约束：
 * <ul>
 *   <li>execute 只能执行一次，重复调用无效</li>
 *   <li>rollback 只能回滚一次，且必须先执行过 execute，否则无效</li>
 *   <li>rollback 过程不会抛出异常（内部捕获并记录日志）</li>
 *   <li>每个子类必须通过 {@link #stage()} 声明自己在生命周期里的位置</li>
 * </ul>
 * <p>
 * 所有服务器组件（配置、传输层、线程追踪等）都继承此类，
 * 由 {@code ListCommand}（在 engine 运行时模块）组合成命令链，实现有序启动和逆序关闭。
 * <p>
 * <b>单次语义（务必注意）</b>：{@code execute} 与 {@code rollback} 各自只生效一次，
 * 且 {@code rollback} 之后本实例<b>不能</b>再 {@code execute}。所以一个组件实例
 * 只能陪一个引擎实例走一遍生命周期，「重启」必须重建组件。
 * 我用 {@link AtomicBoolean} 的 CAS 而不是布尔字段，就是为了让这条「只生效一次」在并发下也成立 ——
 * 关停流程里确实有两条路径（信号、业务主动停）可能同时进来。
 * <p>
 * <b>我为什么把这个类放在契约层</b>：业务扩展 {@code api.extension.Extension} 继承本类，
 * 所以「只想写一个扩展」的消费方也必须能读到它 —— 留在运行时会让消费方被迫依赖整个引擎。
 *
 * @see LifecycleStage
 */
public abstract class Command {

	private AtomicBoolean hasExecuted = new AtomicBoolean(false);
	private AtomicBoolean hasRolledBack = new AtomicBoolean(false);

	protected Command() {
	}

	/**
	 * 本命令在服务器生命周期里占据的阶段。
	 * <p>
	 * {@code ListCommand} 按阶段的枚举顺序执行子命令、逆序回滚 —— 也就是说
	 * <b>这个方法决定顺序，而不是命令被加入命令链的先后</b>。因此新增命令时
	 * 必须回答「它在哪个阶段」；答不上来通常意味着它应该挂在别的组件下面
	 * （例如传输层内部的东西不该直接进引擎命令链）。
	 * <p>
	 * 实现约定：只有本身就是命令链的 {@code ListCommand} 返回
	 * {@link LifecycleStage#COMPOSITE}；其余命令都必须返回一个真正的阶段。
	 * 我让 {@code CommandStageDeclarationTest} 强制这条约定（新增命令忘了声明会被用例拦住）——
	 * 光靠注释的话，第一个不知道这条约定的人就会把它破掉。
	 *
	 * @return 本命令所属的生命周期阶段，不能为 {@code null}
	 */
	public abstract LifecycleStage stage();

	/**
	 * 执行一次。<b>再次执行无效</b>。
	 * <p>
	 * 我把「先置位再执行」而不是「执行完再置位」：执行抛异常时标志已经是 true，
	 * 于是重试不会把同一段初始化再跑一遍 —— 半初始化的组件重跑一次通常比直接失败更糟。
	 *
	 * @throws Throwable 允许抛出异常
	 */
	final public void execute() throws Throwable {
		if (hasExecuted.compareAndSet(false, true)) {
			// 我试过「异常时自动 rollback 再抛出」（下面注释掉的那段），最后放弃了：
			// rollback 是逆序释放，而失败发生在正向的中途，此时自动回滚会把「已经成功的部分」
			// 也按完整流程拆一遍，容易在错误的假设上继续动资源。
			// 现在的做法是让调用方（ListCommand）决定怎么收场。
			// try {
			_executeOnce();
			// 我注释掉这段"回滚后重抛"，是因为回滚本身也可能抛：那样调用方看到的是回滚异常，而不是原始失败原因。
			// rollback();
			// throw t;
			// }
		}
	}

	/**
	 * 回滚一次。<b>未执行过调用无效；再次回滚无效；回滚过程不会也不能抛出异常</b>。
	 * <p>
	 * 我在这里吞掉异常并只记日志，是因为关闭流程必须走完：一个组件释放失败不能阻止
	 * 其它组件释放，否则会留下更多没关掉的东西 —— 现象是进程退不干净，而不是那一条报错。
	 */
	final public void rollback() {
		if (!hasExecuted.get()) {
			return;
		}
		if (hasRolledBack.compareAndSet(false, true)) {
			try {
				_rollbackOnce();
			} catch (Throwable t) {
				EngineLogger.defaultLog.error("<Command> rollback error.", t);
			}
		}
	}

	abstract protected void _executeOnce() throws Throwable;

	abstract protected void _rollbackOnce();
}