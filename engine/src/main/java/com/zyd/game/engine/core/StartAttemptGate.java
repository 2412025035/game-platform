package com.zyd.game.engine.core;
import com.zyd.game.engine.api.core.Command;

/**
 * "一个引擎实例最多启动一次"这道闸门。
 * <p>
 * <b>为什么要有它</b>：{@link Command#execute()} 用 CAS 保证"只执行一次"，
 * 而 {@link com.zyd.game.engine.GameServerEngine} 的命令链里既有每次 {@code start()} 新建的短命命令
 * （{@code EngineLogger}、{@code StartupBanner}），也有构造期创建、被长期持有的组件
 * （{@code config}、{@code transportManager}、{@code sessionRequestLaneCommand}……）。
 * 于是"第二次 start"过去会发生这样的半启动：
 * <ul>
 *   <li>新建的短命命令是全新实例，CAS 放行 → 重新初始化日志、再打一遍 banner；</li>
 *   <li>长期持有的组件 CAS 拦住 → 配置不重载、扩展不重建、<b>传输层不重新监听</b>；</li>
 *   <li>而 {@code start()} 末尾照样把 {@code isRunning} 置为 true。</li>
 * </ul>
 * 结果是"引擎报告自己在运行，但没有任何端口在监听"—— 静默、且从日志上看像启动成功了。
 * <p>
 * <b>为什么不能改成支持重启</b>：{@code SessionRequestLaneCommand} 的回滚调用
 * {@code ActorRuntimeControl.shutdownGracefully()}，关的是**进程级** runtime 且不可逆；
 * 组件本身也都是一次性对象。所以正确的做法不是"让它能重启"，
 * 而是"让不能重启这件事变得可见"：第二次 {@code start()} 直接抛异常并说明原因。
 * <p>
 * <b>并发约定</b>：本类<b>不是</b>线程安全的，必须在 {@link com.zyd.game.engine.GameServerEngine} 的
 * {@code mainLock} 保护下调用 —— 那道锁同时保护 {@code isRunning}/{@code isTerminated}，
 * 三者必须一起判断才不会出现"两个线程都认为自己可以启动"。
 * <p>
 * <b>为什么单独一个类</b>：它是"启动流程"里唯一不依赖配置、端口与网络的部分，
 * 抽出来才能在用例里直接验证（否则要真起一个引擎才能测到这条不变量）。
 */
public final class StartAttemptGate {

	/** 是否已经有人尝试过启动。注意是"尝试"，不是"成功"——见 {@link #tryBegin()} */
	private boolean attempted;

	/**
	 * 尝试占用本次启动机会。
	 * <p>
	 * 一旦返回 {@code true}，闸门就永久关闭：即使随后的启动过程失败并回滚，
	 * 也不允许再试。原因是失败的启动可能已经执行了链上的一部分命令
	 * （例如日志与配置已初始化、pid/port 状态文件已写入），而回滚只保证"执行过的回滚"，
	 * 不保证"可以重来"；重来会得到与首次不同的执行集合，属于不可预期的状态。
	 *
	 * @return {@code true} 表示本次可以开始启动；{@code false} 表示已经尝试过
	 */
	public boolean tryBegin() {
		if (attempted) {
			return false;
		}
		attempted = true;
		return true;
	}

}
