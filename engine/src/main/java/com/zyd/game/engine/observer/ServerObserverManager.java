package com.zyd.game.engine.observer;

import java.lang.reflect.Constructor;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import com.zyd.game.engine.api.core.Command;
import com.zyd.game.engine.api.core.LifecycleStage;
import com.zyd.game.engine.api.observer.ServerObserver;
import com.zyd.game.engine.GameServerEngine;
import com.zyd.game.engine.api.log.EngineLogger;

/**
 * 服务器观察者的登记与调度 —— 本模块生命周期扩展的<b>唯一入口</b>。
 *
 * <p>
 * <b>它做两件事，分别对应两个时点</b>（钩子语义见 {@link ServerObserver} 的类注释）：
 * <ul>
 * <li><b>链内</b>：作为 {@link Command} 挂在 {@link LifecycleStage#OBSERVER} 阶段 ——
 * 启动时反射创建配置里那个观察者并调 {@code onServerInit()}，逆序回滚时调
 * {@code onServerDestroy()}；</li>
 * <li><b>链外</b>：{@link #beforeServerStart()} / {@link #afterServerStop()} 由
 * {@code GameServerEngine.start()} / 关闭线程在<b>整条链之前/之后</b>调用。</li>
 * </ul>
 *
 * <p>
 * <b>观察者列表的构成与顺序</b>：先代码注册的（按注册顺序），配置里那个<b>追加在最后</b>
 * （它在 {@code _executeOnce()} 里才被创建）。{@code onServerDestroy} 按"成功初始化过"
 * 的顺序<b>逆序</b>调用，{@code afterServerStop} 亦逆序 —— 与命令链"严格逆序回滚"一致。
 *
 * <p>
 * <b>为什么不再有 {@code DefaultServerObserver}</b>：未配置类名时过去要 new 一个空实现，
 * 现在 {@link ServerObserver} 的四个钩子都有空实现，"没配"就是"不登记"，
 * 于是那个类被删掉 —— 少一个"为了满足抽象方法而存在"的类。
 *
 * <p>
 * <b>为什么不再是"两个扩展点"</b>：本类过去与 {@code MixServerListenerGroup} 并列
 * （一个配置化、一个代码注册），两个类型、两套钩子名、两个时点，读代码的人要自己发现
 * "它们其实是一件事"。2026-10-12 合并：{@code MixServerListener} / {@code MixServerListenerGroup}
 * / {@code DefaultServerObserver} 三个类已删除，钩子按上面那张表分两个时点。
 *
 * <p>
 * <b>并发约定</b>：{@code observers} 与 {@code initialized} 两个列表<b>只在
 * {@code GameServerEngine.mainLock} 之下读写</b>（{@link #addObserver} 由门面在锁内调用、
 * {@code _executeOnce}/{@code _rollbackOnce} 在链上执行、两个链外钩子也在锁内），
 * 所以不需要并发容器。门面之外的代码<b>不要</b>直接调用本类的方法。
 *
 * @see ServerObserver
 */
public class ServerObserverManager extends Command {

	private final GameServerEngine server;
	/** 已登记的观察者：代码注册的在前，配置创建的在最后。只在 mainLock 之下读写。 */
	private final List<ServerObserver> observers = new ArrayList<ServerObserver>();
	/** 成功执行过 onServerInit 的观察者，逆序回滚的依据。只在 mainLock 之下读写。 */
	private final List<ServerObserver> initialized = new ArrayList<ServerObserver>();

	public ServerObserverManager(GameServerEngine server) {
		super();
		this.server = server;
	}

	/**
	 * 登记一个观察者（由 {@code GameServerEngine.addServerObserver} 在 mainLock 之下调用）。
	 *
	 * @param observer 不能为 {@code null}
	 * @throws IllegalArgumentException observer 为 null
	 */
	public void addObserver(ServerObserver observer) {
		if (observer == null) {
			throw new IllegalArgumentException("ServerObserver 不能为 null");
		}
		observers.add(observer);
	}

	/**
	 * 通知所有观察者"服务器即将启动"（链外·之前，由 {@code start()} 在命令链之前调用）。
	 */
	public void beforeServerStart() {
		for (ServerObserver observer : observers) {
			observer.beforeServerStart();
		}
	}

	/**
	 * 通知所有观察者"服务器开始优雅停服"（链外·之前，P2-2）。
	 * <p>
	 * <b>顺序：注册顺序</b>（与 {@link #beforeServerStart()} 一致）——
	 * 这一步是"通知",不是"释放"，所以不需要逆序；逆序只用于成对的释放钩子。
	 * <p>
	 * <b>单个观察者抛异常不影响其余</b>：停服不能被一个观察者卡住，异常记 WARN 后继续。
	 */
	public void onServerDraining() {
		for (ServerObserver observer : observers) {
			try {
				observer.onServerDraining();
			} catch (Throwable t) {
				EngineLogger.shutdownLog.warn("<ServerObserverManager> 观察者 onServerDraining 抛出异常（继续停服）", t);
			}
		}
	}

	/**
	 * 通知所有观察者"服务器已完全停止"（链外·之后，由关闭线程在整条链回滚之后调用）。
	 * <p>
	 * 逆序：与 {@link #beforeServerStart()} 相反。
	 */
	public void afterServerStop() {
		for (int i = observers.size() - 1; i >= 0; i--) {
			observers.get(i).afterServerStop();
		}
	}

	@Override
	public LifecycleStage stage() {
		return LifecycleStage.OBSERVER;
	}

	@Override
	final protected void _executeOnce() throws Throwable {
		ServerObserver configured = createConfiguredObserver(server.getConfig().getServerObserverClassName());
		if (configured != null) {
			observers.add(configured);
		}
		EngineLogger.defaultLog.info("<ServerObserverManager> notify server observer init... ({} observer(s))", observers.size());
		for (ServerObserver observer : observers) {
			observer.onServerInit();
			// 逐个记账：某个观察者抛异常时，后面的不会收到 onServerInit，
			// 回滚也就只对"确实初始化过"的那些调用 onServerDestroy（配对由 initialized 保证）。
			initialized.add(observer);
		}
	}

	@Override
	final protected void _rollbackOnce() {
		EngineLogger.defaultLog.info("<ServerObserverManager> notify server observer destroy... ({} observer(s))", initialized.size());
		for (int i = initialized.size() - 1; i >= 0; i--) {
			initialized.get(i).onServerDestroy();
		}
	}

	/** 只读快照，供诊断/用例查看当前登记了哪些观察者。 */
	public List<ServerObserver> observersSnapshot() {
		return Collections.unmodifiableList(new ArrayList<ServerObserver>(observers));
	}

	/**
	 * 按配置里的类名反射创建观察者。
	 *
	 * @param className 配置值；为空表示"没配"，返回 {@code null}（不登记，而不是 new 一个空实现）
	 * @return 观察者实例，或 {@code null}
	 * @throws Throwable 类名写错 / 没有无参构造 / 构造抛异常时向上传播，
	 *                   使启动失败（而不是"静默没有观察者"）
	 */
	private static ServerObserver createConfiguredObserver(String className) throws Throwable {
		if (className == null || className.trim().isEmpty()) {
			// 未配置时必须走这里：Class.forName(null) 会抛 NPE，
			// 使 _executeOnce 失败、listCommand 回滚，表现为"服务器静默起不来"。
			return null;
		}
		Class<?> clazz = Class.forName(className);
		Constructor<?> constructor = clazz.getDeclaredConstructor();
		constructor.setAccessible(true);
		return (ServerObserver) constructor.newInstance();
	}

}
