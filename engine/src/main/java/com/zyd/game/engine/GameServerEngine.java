package com.zyd.game.engine;

import com.zyd.game.actor.ActorRuntimeControl;
import com.zyd.game.engine.api.ServerContext;
import com.zyd.game.engine.api.SessionRequestExecutor;
import com.zyd.game.engine.api.core.Command;
import com.zyd.game.engine.api.core.LifecycleStage;
import com.zyd.game.engine.api.event.EventBus;
import com.zyd.game.engine.api.log.EngineLogger;
import com.zyd.game.engine.api.log.LogContext;
import com.zyd.game.engine.api.message.Response;
import com.zyd.game.engine.api.message.cmd.CmdPbResponse;
import com.zyd.game.engine.api.metrics.EngineMetrics;
import com.zyd.game.engine.api.observer.ServerObserver;
import com.zyd.game.engine.api.session.Session;
import com.zyd.game.engine.api.session.SessionIdentifier;
import com.zyd.game.engine.config.EngineConfig;
import com.zyd.game.engine.core.ListCommand;
import com.zyd.game.engine.core.LoggingCommand;
import com.zyd.game.engine.core.RuntimeStatusFileCommand;
import com.zyd.game.engine.core.StartAttemptGate;
import com.zyd.game.engine.core.StartupBanner;
import com.zyd.game.engine.core.ThreadUsageTracker;
import com.zyd.game.engine.extension.ExtensionManager;
import com.zyd.game.engine.handler.MessageHandlerFactory;
import com.zyd.game.engine.handler.ProtoResourceLoadState;
import com.zyd.game.engine.observer.ServerObserverManager;
import com.zyd.game.engine.session.EventBusProvider;
import com.zyd.game.engine.session.SessionRequestLane;
import com.zyd.game.engine.session.SessionRequestLaneCommand;
import com.zyd.game.engine.session.SessionRuntimeView;
import com.zyd.game.engine.transport.TransportManager;
import com.zyd.game.engine.transport.kcp.KcpSessionKeyRegistry;
import com.zyd.game.engine.transport.udp.UdpClaimRegistry;
import com.zyd.game.protobuf.support.Message;

import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 游戏服务器引擎的核心实现类。
 * <p>
 * 采用 {@link ListCommand}（命令链模式）管理启动/关闭生命周期，
 * 各组件按 {@link LifecycleStage} 顺序启动，关闭时严格逆序回滚，确保资源正确释放。
 * <p>
 * <b>启动顺序不再写在这里</b>：顺序由每个命令自己声明的 {@link LifecycleStage} 决定
 * （见 {@link ListCommand#resolvedCommandOrder()}）。这样做的原因是过去顺序只存在于
 * 本类 {@code start()} 里 {@code addCommand} 的书写行序中，把它抄一份到 javadoc 必然漂移。
 * 要看实际顺序，请查 {@link LifecycleStage}，或直接调
 * {@link #resolvedLifecycleOrder()}。
 * <p>
 * <b>一个实例只能启动一次</b>：命令链里的组件是构造期创建、被长期持有的，
 * 且 {@link Command} 的 execute/rollback 都是单次语义；请求通道关闭时还会关闭
 * <b>进程级</b>的 actor runtime。因此第二次 {@code start()} 会抛
 * {@link IllegalStateException}，而不是像过去那样"静默半启动"（日志与 banner 重新跑一遍，
 * 但配置不重载、扩展不重建、<b>端口不再监听</b>，而 {@code isRunning} 却是 true）。
 *
 * @see ListCommand
 * @see LifecycleStage
 * @see StartAttemptGate
 */
public class GameServerEngine implements ServerContext, SessionRuntimeView {

	/**
	 * 关闭流程线程名，命名风格是 {@code <模块>-<用途>}（与 actor 的
	 * {@code actor-module-permit-reporter} 一致）。
	 *
	 * <p>
	 * <b>为什么值得钉成常量</b>：整条命令链的回滚与 {@link ServerObserver#afterServerStop}
	 * 都在这条线程上执行，排查"关服卡住"时要靠它从 jstack / 线程转储里认出这条路径，
	 * 所以 javadoc 里会引用它 —— 两处字面量迟早漂移（历史上前缀还是外部的产品名 {@code MS-}）。
	 */
	private static final String SHUTDOWN_THREAD_NAME = "engine-shutdown";

	/**
	 * 契约层用的会话串行执行器：只入队、不阻塞
	 * <p>
	 * 用匿名类而不是方法引用（{@code SessionRequestLane::submit}）：
	 * 方法引用在<b>求值</b>时就可能触发 {@code SessionRequestLane} 的类初始化（连带 actor 登记），
	 * 而字段初始化是在本类构造期求值的；匿名类把"触发初始化"推迟到真正提交任务那一刻，
	 * 与"启动期才 bootstrap 通道"的顺序一致。
	 * <p>
	 * <b>为什么不是 static</b>（P2-1，2026-12-07）：它要给本引擎的可观测出口回调
	 * {@code onRequestRejected()}，那需要一个实例引用（{@code metrics()}）。
	 * 每个引擎一个执行器实例没有额外成本（它只转发到进程级的 {@code SessionRequestLane}）。
	 */
	private final SessionRequestExecutor SESSION_REQUEST_EXECUTOR = new SessionRequestExecutor() {
		@Override
		public void submit(int sessionIdKey, Runnable task) {
			SessionRequestLane.submit(sessionIdKey, task);
		}

		@Override
		public boolean trySubmit(int sessionIdKey, Runnable task) {
			// 背压在这里闭环（P1-3）：邮箱满时返回 false，由 MessageAsynHandler 释放缓冲并回调。
			boolean accepted = SessionRequestLane.trySubmit(sessionIdKey, task);
			if (!accepted) {
				// P2-1：拒绝计数走可观测出口（默认 NOOP，零依赖）。
				metrics().onRequestRejected();
			}
			return accepted;
		}
	};

	/** 服务器是否正在运行 */
	private volatile boolean isRunning = false;
	/** 服务器是否已完全终止（关闭完成） */
	private boolean isTerminated = true;
	/**
	 * 启动期"actor 模块配置自检"的结论：配置里写了 {@code <Module>} 但没有任何模块登记的名字。
	 * <p>
	 * {@code null} 表示自检<b>没跑</b>（还没 start，或 start 失败），空表表示跑了且没发现问题。
	 * 两者必须能区分 —— 否则"没跑"会被读成"没问题"。
	 * <p>
	 * 为什么记在引擎上而不是只打日志：本仓库的测试树没有日志捕获设施，
	 * 只打日志的话"引擎到底有没有在启动末尾调这个自检"就<b>无法被用例守住</b>
	 * （删掉那行调用，所有用例照样绿）。这个字段让接线变成可断言的。
	 */
	private volatile List<String> startupActorConfigAudit;
	/**
	 * 命令链，管理所有组件的启动/关闭顺序。
	 * <p>
	 * <b>为什么在构造期装配一次、而不是每次 start() 现装配</b>：
	 * 链上的组件大多是本类持有的长期对象（config / transportManager / extensionManager……），
	 * 每次 start() 重新 {@code addCommand} 只会往里塞重复项，而那些对象自己的
	 * {@code execute()} 早已被 CAS 拦住 —— 结果是"看起来装配了 11 个，实际只跑了新 new 出来的那两个"。
	 * 装配一次之后，链的内容与实例字段一一对应，不会再出现这种"部分执行"。
	 */
	private final ListCommand listCommand = new ListCommand();
	/** 服务器配置 */
	private final EngineConfig config;
	/** 线程使用追踪器 */
	private final ThreadUsageTracker threadTrack;
	/** 服务器观察者管理器（生命周期回调） */
	private final ServerObserverManager serverObserverManager;
	/** 事件总线提供者 */
	private final EventBusProvider eventBusProvider;
	/** 扩展模块管理器 */
	private final ExtensionManager extensionManager;
	/** 消息处理器工厂 */
	private final MessageHandlerFactory messageHandlerFactory;
	/**
	 * 可观测出口（P2-1）：默认 {@link EngineMetrics#NOOP}，部署方在 {@code start()} 之前
	 * 用 {@link #setMetrics(EngineMetrics)} 注册。{@code volatile}：运行期也可能被替换（例如热切换上报目标）。
	 */
	private volatile EngineMetrics metrics = EngineMetrics.NOOP;
	/**
	 * proto 资源批次去重状态（<b>引擎实例级</b>：同 JVM 里多个引擎的路径可以不同，不能做成 static）。
	 * <p>
	 * 归 {@link MessageHandlerFactory} 在批次开始时重置，{@code CmdPbMessageHandler} 用它避免
	 * 「带序号 / 不带序号」两个处理器把同一份描述符集与映射表各解析一遍（P0-6）。
	 */
	private final ProtoResourceLoadState protoResourceLoadState;
	/** 会话请求通道命令（按会话串行化请求处理，内部是 actor 模块） */
	private final SessionRequestLaneCommand sessionRequestLaneCommand;
	/** 传输层管理器 */
	private final TransportManager transportManager;
	/** 主锁，保护启动/关闭状态的并发安全 */
	private final ReentrantLock mainLock;
	/** 关闭等待条件变量 */
	private final Condition waitCondition;
	/** 启动次数闸门（见 {@link StartAttemptGate}），必须在 {@link #mainLock} 保护下使用 */
	private final StartAttemptGate startGate = new StartAttemptGate();

	public GameServerEngine() {
		this.mainLock = new ReentrantLock();
		this.waitCondition = mainLock.newCondition();
		this.config = new EngineConfig();
		this.threadTrack = new ThreadUsageTracker();
		this.serverObserverManager = new ServerObserverManager(this);
		this.eventBusProvider = new EventBusProvider();
		this.extensionManager = new ExtensionManager(this);
		this.messageHandlerFactory = new MessageHandlerFactory(this);
		this.protoResourceLoadState = new ProtoResourceLoadState();
		this.sessionRequestLaneCommand = new SessionRequestLaneCommand();
		this.transportManager = new TransportManager(this);
		buildLifecycle();
	}

	/**
	 * 装配命令链（只在构造期调用一次）。
	 * <p>
	 * 这里的书写顺序<b>不影响</b>启动顺序：每个命令通过 {@link Command#stage()} 声明阶段，
	 * {@link ListCommand} 按阶段排序执行。所以本方法可以按"字段归属"来组织，
	 * 不必为了顺序把语句摆成特定次序。
	 */
	private void buildLifecycle() {
		listCommand.addCommand(new LoggingCommand());
		listCommand.addCommand(new StartupBanner());
		listCommand.addCommand(config);
		listCommand.addCommand(new RuntimeStatusFileCommand(config::statusPortForStatusFile, config::getWorkspaceConfigPath));
		listCommand.addCommand(serverObserverManager);
		listCommand.addCommand(extensionManager);
		listCommand.addCommand(sessionRequestLaneCommand);
		listCommand.addCommand(messageHandlerFactory);
		listCommand.addCommand(transportManager);
		listCommand.addCommand(threadTrack);
	}

	/**
	 * 本引擎实际会按什么顺序启动（排查用）。
	 * <p>
	 * 存在的意义是"顺序可查询"：出问题时不必去读 {@code buildLifecycle()} 的行序，
	 * 也不依赖 javadoc 里那份可能过期的清单。
	 *
	 * @return 按 {@link LifecycleStage} 排序后的命令列表（只读快照）
	 */
	public java.util.List<Command> resolvedLifecycleOrder() {
		return listCommand.resolvedCommandOrder();
	}

	/**
	 * 登记一个生命周期观察者（见 {@link ServerObserver} 的四个钩子）。
	 * <p>
	 * 可多个；与 {@code engine.yaml} 的 {@code serverObserver.className} 可以同时用，
	 * 配置创建的那个排在所有代码注册的之后。必须在 {@link #start()} 之前调用 ——
	 * 启动后再登记不会补发已经过去的钩子。
	 */
	public void addServerObserver(ServerObserver serverObserver) {
		ReentrantLock mainLock = this.mainLock;
		mainLock.lock();
		try {
			this.serverObserverManager.addObserver(serverObserver);
		} finally {
			mainLock.unlock();
		}
	}

	/**
	 * 启动末尾的 actor 模块配置自检：配置里写了 {@code <Module>} 但没有任何模块登记的，各打一条 WARN。
	 * <p>
	 * <b>为什么这条自检必须存在</b>：框架里另有一条周期上报也在查同一件事，但它被
	 * {@code ActorObservation.ENABLED} 门控、<b>默认关闭</b>。于是默认部署下
	 * {@code <Module name="ms_sesion">} 这种笔误<b>一个字都不会提示</b>：覆盖不生效、
	 * 额度仍用 {@code Common.moduleMaxConcurrentTasks}，而启动日志的
	 * {@code source=default(Common)} 与"故意没配"逐字一样 —— 连"配了"这个事实都看不出来。
	 * <p>
	 * <b>为什么放在这里</b>：模块是陆续登记的（每个 {@code ActorTypeEntry} 构造时登记一个），
	 * 在第一个模块登记时查会把还没登记的模块全报成"配了没生效"。
	 * {@code listCommand.execute()} 返回时命令链已经跑完，模块集合就稳定了。
	 * <p>
	 * <b>绝不能让自检影响启动</b>：它只是诊断，任何异常都降级成一条 WARN
	 * （一条配置告警不该有能力让服务起不来）。
	 */
	private void auditActorModuleConfiguration() {
		try {
			List<String> unmatched = ActorRuntimeControl.auditConfiguredModules();
			this.startupActorConfigAudit = Collections.unmodifiableList(unmatched);
		} catch (Throwable t) {
			// 读不到就当"没查成"，不写空表 —— 空表意味着"查了、没问题"，两者不能混。
			this.startupActorConfigAudit = null;
			EngineLogger.defaultLog.warn(
					"<GameServerEngine> actor 模块配置自检失败（不影响启动），"
							+ "配置里 <Module> 与实际登记的模块可能对不上", t);
		}
	}

	/**
	 * 启动期 actor 模块配置自检的结论。
	 * <p>
	 * 定位：<b>诊断读数</b>，不是业务 API。{@code null} = 自检没跑（还没 start，或 start 失败），
	 * 空表 = 跑了且"配置里每个 {@code <Module>} 都有模块登记"。
	 * <p>
	 * 两者必须能区分：把"没跑"读成"没问题"正是这类自检最常见的误用。
	 *
	 * @return 配置里写了 {@code <Module>} 但没有任何模块登记的名字（只读）；自检未运行时为 {@code null}
	 */
	public List<String> startupActorConfigAudit() {
		return startupActorConfigAudit;
	}

	/**
	 * 发起start请求阻塞直到完成。
	 * <p>
	 * <b>失败路径</b>：本实例只能启动一次，第二次调用抛 {@link IllegalStateException}
	 * （理由见类注释）。启动过程中某一步失败时，会回滚已执行的命令并把错误打进日志，
	 * 但<b>不会</b>重置闸门 —— 失败之后不允许重试，因为"重试"只会执行命令链的一个子集。
	 * <p>
	 * 成功返回前会做一次 actor 模块配置自检（{@link #startupActorConfigAudit()}），
	 * 因为只有这时"所有模块都登记完了"才成立。
	 *
	 * @throws IllegalStateException 本实例已经尝试过启动
	 */
	public void start() {
		ReentrantLock mainLock = this.mainLock;
		mainLock.lock();
		try {
			if (isRunning) {
				EngineLogger.defaultLog.warn("<GameServerEngine> start ignored: server is already running.");
				return;
			}
			if (!isTerminated) {
				EngineLogger.defaultLog.warn("<GameServerEngine> start ignored: previous shutdown is still in progress.");
				return;
			}
			if (!startGate.tryBegin()) {
				throw new IllegalStateException(
						"GameServerEngine 实例只能启动一次：命令链上的组件是单次执行的"
								+ "（Command.execute 用 CAS 保证只跑一次），"
								+ "且请求通道关闭时会关闭进程级的 actor runtime（不可逆）。"
								+ "再启动一次会得到 isRunning=true 但没监听端口、没加载扩展的实例。"
								+ "需要重启请新建 GameServerEngine 实例（actor runtime 需要新进程）。");
			}
			this.serverObserverManager.beforeServerStart();
			try {
				listCommand.execute();
				// 命令链跑完 = 所有模块都登记完了（模块是各自 ActorTypeEntry 构造时登记的），
				// 此时才能安全地做"配置里配了、但没有任何模块登记"的自检 —— 早了会误报，
				// 晚了（或只在周期上报里做）在默认配置下永远不会发生。
				auditActorModuleConfiguration();
				isRunning = true;
				isTerminated = false;
			} catch (Throwable t) {
				EngineLogger.defaultLog.error("<GameServerEngine> server start error.", t);
				listCommand.rollback();
				// 成对保证：beforeServerStart 已经发过了，失败路径也要发 afterServerStop，
				// 否则观察者里"启动前申请、停止后释放"的资源在启动失败时会漏释放。
				// 这里不会与关闭线程重复调用：启动失败时 isRunning 保持 false，
				// shutdown() 会直接返回，只有正常启动的那条路才走关闭线程。
				this.serverObserverManager.afterServerStop();
			}
		} finally {
			mainLock.unlock();
		}
	}

	/**
	 * @param timeout maxWaitTimeOut
	 * @param unit    timeUnit
	 * @return {@code true} shutdown {@code false} waitTimeOut
	 * @throws InterruptedException throw when wait is interrupted
	 */
	public boolean awaitServerShutdown(long timeout, TimeUnit unit) throws InterruptedException {
		ReentrantLock mainLock = this.mainLock;
		long nanos = unit.toNanos(timeout);
		mainLock.lock();
		try {
			for (; ; ) {
				if (isTerminated) return true;
				if (nanos <= 0)
					return false;
				nanos = waitCondition.awaitNanos(nanos);
			}
		} finally {
			mainLock.unlock();
		}
	}

	/**
	 * 发起 shutdown 请求（<b>非阻塞</b>）。宽限期取 {@code engine.yaml} 的 {@code shutdownDrainTimeoutMS}。
	 * <p>
	 * 默认 {@code 0} = 立即停服（与改造前一致）。大于 0 时见
	 * {@link #shutdown(long, TimeUnit)}。
	 */
	public void shutdown() {
		long drainMS;
		ReentrantLock mainLock = this.mainLock;
		mainLock.lock();
		try {
			if (!isRunning || isTerminated) {
				return;
			}
			// 配置在 CONFIG 阶段已加载（只有 start 成功才会 isRunning），这里读是安全的。
			drainMS = config.getShutdownDrainTimeoutMS();
		} finally {
			mainLock.unlock();
		}
		shutdown(drainMS, TimeUnit.MILLISECONDS);
	}

	/**
	 * 发起 shutdown 请求（<b>非阻塞</b>），并指定优雅停服的宽限期（P2-2，2026-12-07）。
	 *
	 * <p>
	 * <b>两个阶段</b>
	 * <ol>
	 *   <li><b>DRAINING</b>（只在 {@code drainTimeout > 0} 时）：通知观察者
	 *       {@code onServerDraining()}（可广播停服公告）→ 停止所有端点接受<b>新</b>连接 →
	 *       等已入队的请求排空，最多 {@code drainTimeout}；</li>
	 *   <li><b>SHUTDOWN</b>：回滚命令链（关会话、处理器、扩展……），再通知
	 *       {@code afterServerStop()}。</li>
	 * </ol>
	 * <b>超时不等于失败</b>：宽限期内没排空就记 WARN 后继续强制关闭 ——
	 * 卡住不停比丢几条请求更糟。
	 *
	 * @param drainTimeout 宽限期（{@code <= 0} 表示不等，直接回滚）
	 * @param unit         时间单位（不能为 {@code null}）
	 */
	public void shutdown(long drainTimeout, TimeUnit unit) {
		ReentrantLock mainLock = this.mainLock;
		mainLock.lock();
		try {
			if (!isRunning || isTerminated) {
				return;
			}
			isRunning = false;
			final long drainNanos = unit.toNanos(Math.max(0L, drainTimeout));
			// 关闭流程跑在另一条线程上：在调用线程上捕获关联字段（关服日志要能追到"谁触发的"）。
			// 注意 capture 必须在 new Thread 之前 —— 写进 run() 里捕获到的是新线程的空表。
			Runnable shutdownTask = LogContext.wrap(new Runnable() {
				@Override
				public void run() {
					// DRAINING 不占 mainLock：排空要等 actor 线程，占着锁会挡住 awaitServerShutdown 的其它调用。
					if (drainNanos > 0) {
						drain(drainNanos);
					}
					mainLock.lock();
					try {
						listCommand.rollback();
							GameServerEngine.this.serverObserverManager.afterServerStop();
						isTerminated = true;
						waitCondition.signalAll();
					} finally {
						mainLock.unlock();
					}
				}
			});
			Thread shutdownThread = new Thread(shutdownTask, SHUTDOWN_THREAD_NAME);
			shutdownThread.setDaemon(false);
			shutdownThread.start();
		} finally {
			mainLock.unlock();
		}
	}

	/**
	 * DRAINING 阶段：通知观察者 → 停监听 → 等在途排空（有上限）。
	 * <p>
	 * 每一步的异常都只记 WARN 并继续：停服不能被一个观察者或一个端点卡住。
	 */
	private void drain(long drainNanos) {
		long drainMS = TimeUnit.NANOSECONDS.toMillis(drainNanos);
		EngineLogger.shutdownLog.info("<GameServerEngine> 优雅停服：停止接受新连接，等待在途请求排空（最多 {}ms）", drainMS);
		try {
			serverObserverManager.onServerDraining();
		} catch (Throwable t) {
			EngineLogger.shutdownLog.warn("<GameServerEngine> onServerDraining 抛出异常（继续停服）", t);
		}
		try {
			transportManager.stopAcceptingNewConnections();
		} catch (Throwable t) {
			EngineLogger.shutdownLog.warn("<GameServerEngine> 停止监听时抛出异常（继续停服）", t);
		}
		if (SessionRequestLane.awaitDrained(drainMS)) {
			EngineLogger.shutdownLog.info("<GameServerEngine> 在途请求已排空，继续关闭");
		} else {
			EngineLogger.shutdownLog.warn("<GameServerEngine> 宽限期（{}ms）内未排空：仍有 {} 条在途请求，强制继续关闭",
					drainMS, SessionRequestLane.inFlightTaskCount());
		}
	}
	
	public boolean isRunning() {
		return isRunning;
	}

	public EngineConfig getConfig() {
		return config;
	}

	public ThreadUsageTracker getThreadTrack() {
		return threadTrack;
	}

	public EventBusProvider getEventBusProvider() {
		return eventBusProvider;
	}

	/**
	 * 传输层管理器（发响应、关会话、查会话都从这里走）。
	 * <p>
	 * 注意返回的是<b>管理器</b>而不是某个具体传输实现：引擎当前硬编码创建
	 * {@code TCPNettyEngine}（详见 {@code TransportManager} 的类注释）。
	 */
	public TransportManager getTransportManager() {
		return transportManager;
	}

	public MessageHandlerFactory getMessageHandlerFactory() {
		return messageHandlerFactory;
	}

	/**
	 * 注册可观测实现（P2-1）。传 {@code null} 等价于 {@link EngineMetrics#NOOP}。
	 * <p>
	 * <b>建议在 {@code start()} 之前调用</b>：那样启动期的会话/请求也会被计入。
	 * 运行期替换也是安全的（字段 {@code volatile}），但会丢失切换前未采集的那一小段。
	 *
	 * @param metrics 实现（{@code null} = 回到 NOOP）
	 */
	public void setMetrics(EngineMetrics metrics) {
		this.metrics = metrics == null ? EngineMetrics.NOOP : metrics;
	}

	/**
	 * 当前的可观测实现；未注册时是 {@link EngineMetrics#NOOP}（所有回调为空方法）。
	 * <p>
	 * <b>定位：引擎内部接线</b>（Inbound/Outbound/会话开关在内部回调它）。
	 * 业务侧不要用它做判断，也不要在热路径上反复取它 —— 直接持有一份引用即可。
	 */
	public EngineMetrics metrics() {
		return metrics;
	}

	/**
	 * proto 资源批次去重状态。
	 * <p>
	 * <b>定位：引擎内部接线，不是业务 API</b>。{@code MessageHandlerFactory} 在启动/重载批次开始时
	 * 调 {@code beginBatch()}，{@code CmdPbMessageHandler} 用 {@code tryClaim(...)} 决定
	 * 「这一批由谁来真正读盘」。放在引擎上而不是做成静态，是为了让同 JVM 的多个引擎互不影响。
	 *
	 * @return 本引擎实例的去重状态（非 {@code null}）
	 */
	public ProtoResourceLoadState protoResourceLoadState() {
		return protoResourceLoadState;
	}

	public ExtensionManager getExtensionManager() {
		return extensionManager;
	}
	
	
	
	public Session getSession(SessionIdentifier identifier) {
		return transportManager.getSession(identifier);
	}

	/**
	 * {@inheritDoc}
	 * <p>
	 * 选响应帧格式（带 / 不带序号）与组帧都在运行时完成：契约层只报"发什么"，
	 * 不碰 {@code MessageHandlerFactory} 与 {@code TransportManager}。
	 */
	@Override
	public void sendCmdPbResponse(String cmd, Message responseMsg, Collection<? extends SessionIdentifier> recipients) {
		CmdPbResponse response = config.enableCmdPbResponseWithSeq()
				? messageHandlerFactory.getCmdPbWithSeqMessageHandler().createResp()
				: messageHandlerFactory.getCmdPbWithoutSeqMessageHandler().createResp();
		response.setContent(cmd, responseMsg);
		transportManager.sendResponse(response, recipients);
	}

	@Override
	public boolean enableCmdPbResponseWithSeq() {
		return config.enableCmdPbResponseWithSeq();
	}

	@Override
	public void sendResponse(Response response, SessionIdentifier... recipients) {
		transportManager.sendResponse(response, recipients);
	}

	@Override
	public void sendResponse(Response response, Collection<? extends SessionIdentifier> recipients) {
		transportManager.sendResponse(response, recipients);
	}

	@Override
	public void registerCmdListeners(Object extensionInstance) {
		extensionManager.addListeners(extensionInstance);
	}

	@Override
	public Collection<EventBus> eventBuses() {
		return eventBusProvider.getEventBuses();
	}

	@Override
	public SessionRequestExecutor sessionRequestExecutor() {
		return SESSION_REQUEST_EXECUTOR;
	}

	/**
	 * {@inheritDoc}
	 * <p>
	 * 两步都走"先按标识查出会话"这条路（{@link SessionIdentifier} 上没有
	 * {@code setValidated()}）：查不到就<b>不做任何事并返回 {@code null}</b> ——
	 * 那是正常竞态（登录响应还没发出去客户端就断了），不是错误；但必须留下痕迹，
	 * 否则"业务调了 {@code completeLogin} 却没生效"没有任何线索。
	 */
	@Override
	public byte[] completeLogin(SessionIdentifier reliableSession) {
		if (reliableSession == null) {
			EngineLogger.defaultLog.warn("<GameServerEngine> completeLogin 收到 null 会话，本次调用不做任何事。"
					+ "请传当前请求的会话（登录处理方法最后一个参数）。");
			return null;
		}
		Session session = transportManager.getSession(reliableSession);
		if (session == null) {
			EngineLogger.defaultLog.warn("<GameServerEngine> completeLogin 找不到会话 sessionId={}（已断开？），"
					+ "本次调用不做任何事：既没有置为已验证，也没有签发认领凭证。",
					reliableSession.getSessionIdKey());
			return null;
		}
		session.setValidated();
		UdpClaimRegistry registry = transportManager.getUdpClaimRegistry();
		if (registry == null) {
			// 本引擎没有 UDP 端点：这是合法配置（只提供 TCP / WS），不是错误。
			EngineLogger.defaultLog.debug("<GameServerEngine> completeLogin: 本引擎没有 UDP 端点，"
					+ "不签发认领凭证（sessionId={}）", reliableSession.getSessionIdKey());
			return null;
		}
		// 绑定的用【查出来的那条会话对象】而不是调用方传来的标识符：两者按值相等（上一步刚查过），
		// 但登记表要把这个对象存进票里，之后靠它问"这条可靠会话还在不在"——
		// 存引擎自己表里那个对象，问题就永远只有"它还在吗"，不会多出"它是不是同一个"。
		byte[] ticket = registry.issue(session);
		// 每会话密钥（若端点启用了 perSessionKeys）：由“PSK + 刚签发的凭证”派生并登记。
		// 客户端拿同一张凭证 + 同一个 PSK 算出同一把钥匙；PSK 仍作为兜底。
		KcpSessionKeyRegistry keyRegistry = transportManager.getKcpSessionKeyRegistry();
		if (keyRegistry != null && ticket != null) {
			keyRegistry.issue(ticket, session);
		}
		return ticket;
	}
}