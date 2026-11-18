package com.zyd.game.engine;

import com.zyd.game.actor.ActorRuntimeControl;
import com.zyd.game.engine.config.EngineConfig;
import com.zyd.game.engine.api.ServerContext;
import com.zyd.game.engine.api.SessionRequestExecutor;
import com.zyd.game.engine.api.event.EventBus;
import com.zyd.game.engine.api.message.Response;
import com.zyd.game.engine.api.message.cmd.CmdPbResponse;
import com.zyd.game.protobuf.support.Message;
import com.zyd.game.engine.session.EventBusProvider;
import com.zyd.game.engine.extension.ExtensionManager;
import com.zyd.game.engine.handler.MessageHandlerFactory;
import com.zyd.game.engine.session.SessionRequestLaneCommand;
import com.zyd.game.engine.session.SessionRequestLane;
import com.zyd.game.engine.api.session.Session;
import com.zyd.game.engine.api.session.SessionIdentifier;
import com.zyd.game.engine.transport.TransportManager;
import com.zyd.game.engine.transport.kcp.KcpSessionKeyRegistry;
import com.zyd.game.engine.transport.udp.UdpClaimRegistry;

import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import com.zyd.game.engine.core.AvoidMultipleStartup;
import com.zyd.game.engine.api.core.Command;import com.zyd.game.engine.api.core.LifecycleStage;
import com.zyd.game.engine.core.ListCommand;
import com.zyd.game.engine.core.LoggingCommand;
import com.zyd.game.engine.core.StartupBanner;
import com.zyd.game.engine.api.log.EngineLogger;
import com.zyd.game.engine.api.log.LogContext;
import com.zyd.game.engine.core.ThreadUsageTracker;
import com.zyd.game.engine.api.observer.ServerObserver;
import com.zyd.game.engine.observer.ServerObserverManager;
import com.zyd.game.engine.core.StartAttemptGate;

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
public class GameServerEngine implements ServerContext {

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
	 * 契约层用的会话串行执行器：只入队、不阻塞，具体实现是
	 * {@link SessionRequestLane#submitCritical}。
	 * <p>
	 * 用匿名类而不是方法引用（{@code SessionRequestLane::submitCritical}）：
	 * 方法引用在<b>求值</b>时就可能触发 {@code SessionRequestLane} 的类初始化（连带 actor 登记），
	 * 而静态字段是在本类构造期求值的；匿名类把"触发初始化"推迟到真正提交任务那一刻，
	 * 与"启动期才 bootstrap 通道"的顺序一致。
	 */
	private static final SessionRequestExecutor SESSION_REQUEST_EXECUTOR = new SessionRequestExecutor() {
		@Override
		public void submitCritical(int sessionIdKey, Runnable task) {
			SessionRequestLane.submitCritical(sessionIdKey, task);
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
		this.eventBusProvider = new EventBusProvider(this);
		this.extensionManager = new ExtensionManager(this);
		this.messageHandlerFactory = new MessageHandlerFactory(this);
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
		listCommand.addCommand(new AvoidMultipleStartup(config::getTCPSeverPort, config::getWorkspaceConfigPath));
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
	 * <b>为什么放在这里</b>：模块是陆续登记的（每个 {@code ModuleActorEntry} 构造时登记一个），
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
				// 命令链跑完 = 所有模块都登记完了（模块是各自 ModuleActorEntry 构造时登记的），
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
	 * 发起shutdown请求非阻塞
	 */
	public void shutdown() {
		ReentrantLock mainLock = this.mainLock;
		mainLock.lock();
		try {
			if (!isRunning || isTerminated) {
				return;
			}
			isRunning = false;
			// 关闭流程跑在另一条线程上：在调用线程上捕获关联字段（关服日志要能追到"谁触发的"）。
			// 注意 capture 必须在 new Thread 之前 —— 写进 run() 里捕获到的是新线程的空表。
			Runnable shutdownTask = LogContext.wrap(new Runnable() {
				@Override
				public void run() {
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