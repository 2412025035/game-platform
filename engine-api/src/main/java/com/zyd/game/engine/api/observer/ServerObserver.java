package com.zyd.game.engine.api.observer;

/**
 * 服务器生命周期观察者 —— 我把它做成引擎<b>唯一</b>的生命周期扩展点。
 *
 * <p>
 * <b>怎么被创建</b>：两种方式，可以同时用，钩子的调用顺序就是"注册顺序"，
 * 而配置里那个实例<b>总是排在最后</b>（它在 {@code start()} 时才被反射创建）：
 * <ul>
 * <li><b>配置化</b>：{@code engine.yaml} 的 {@code serverObserver.className} 指向本类的子类，
 * 由运行时的 {@code ServerObserverManager} 在启动期用 {@code Class.forName} +
 * 无参构造反射创建（一个引擎实例最多一个）；</li>
 * <li><b>代码注册</b>：运行时的 {@code GameServerEngine#addServerObserver}
 * （可多个，用于"同一进程内嵌两套逻辑"或测试替身）。</li>
 * </ul>
 *
 * <p>
 * <b>四个钩子覆盖两个时点（改这里之前先看这张表）</b>：
 * <table>
 * <caption>钩子与其时点</caption>
 * <tr><th>钩子</th><th>被谁调用</th><th>时点（相对命令链）</th></tr>
 * <tr><td>{@link #beforeServerStart()}</td><td>{@code GameServerEngine.start()}</td>
 * <td><b>链外·之前</b>：配置还没加载（读不到 {@code engine.yaml} 的值）</td></tr>
 * <tr><td>{@link #onServerInit()}</td><td>{@code ServerObserverManager}（阶段 {@code OBSERVER}）</td>
 * <td><b>链内</b>：配置与防重复启动已完成、扩展尚未初始化</td></tr>
 * <tr><td>{@link #onServerDestroy()}</td><td>{@code ServerObserverManager} 的逆序回滚</td>
 * <td><b>链内·逆序</b>：传输/处理器/扩展已拆、配置尚未回滚</td></tr>
 *   <tr><td>{@link #onServerDraining()}</td><td>{@code GameServerEngine} 的关闭线程（<b>回滚之前</b>）</td>
 * <td><b>链外·之前</b>：只在带优雅停服宽限期（{@code shutdownDrainTimeoutMS > 0}）时调用；
 * 监听端口已停、在途请求还在排空</td></tr>
 *   <tr><td>{@link #afterServerStop()}</td><td>{@code GameServerEngine} 的关闭线程</td>
 * <td><b>链外·之后</b>：整条命令链已全部回滚</td></tr>
 * </table>
 * 两对钩子<b>不是重复</b>：链内那对能读配置、能给扩展备资源（{@code LifecycleStage.OBSERVER}
 * 的说明），链外那对能覆盖"配置都还没加载"和"全部拆完"这两个时点。
 *
 * <p>
 * <b>成对保证</b>：{@code beforeServerStart} 一定会配一个 {@code afterServerStop} ——
 * 包括"启动失败"那条路径（启动失败时 {@code GameServerEngine} 在回滚之后也会调它）。
 * 链内那对按<b>观察者粒度</b>配对：只有 {@code onServerInit} 成功返回过的观察者才会收到
 * {@code onServerDestroy}，且顺序与初始化相反。
 *
 * <p>
 * <b>异常语义</b>：四个钩子里抛出的异常都会向上传播 ——
 * 链内的两个会让启动/关闭失败（观察者初始化失败 = 启动失败，这是有意的：
 * 资源没备好时不要带着半个服务器跑）；链外的两个由调用方记日志。
 * <b>不要在钩子里吞异常</b>：吞掉之后"资源没备好"只会表现为后续业务随机失败。
 *
 * <p>
 * <b>并发约定</b>：四个钩子都不保证在特定线程上被调用（{@code beforeServerStart} 在
 * {@code start()} 的调用线程、{@code afterServerStop} 在 {@code engine-shutdown}、
 * 链内的两个在命令链执行线程），但<b>一定在 {@code GameServerEngine.mainLock} 之下</b>，
 * 因此钩子之间不会并发。观察者内部若另起线程，需自行同步。
 *
 * @see com.zyd.game.engine.api.core.LifecycleStage#OBSERVER
 */
public abstract class ServerObserver {

	/*
	  我为什么把四个钩子做成 public（而不是 protected）：它们由运行时模块的 ServerObserverManager /
	  GameServerEngine 调用，而调用方与本类不在同一个包（拆模块之后必然如此）。
	  protected 只对"同包"或"子类"可见，管理类两者都不是，所以必须放宽到 public。
	  约定：这些钩子<b>由引擎调用</b>，扩展作者只在子类里覆写，不要在业务代码里手动调用。
	*/

	/**
	 * 整条命令链开始之前回调（链外·之前）。我把它留在链外，是为了覆盖"配置都还没加载"这个时点。
	 * <p>
	 * 此时<b>配置还没加载</b>（{@code EngineConfig} 是链上第 3 个命令），所以这里拿不到
	 * 端口、工作区路径等配置值；适合做"与配置无关的进程级准备"（设置系统属性、
	 * 建立全局监控上报等）。需要读配置的准备请写在 {@link #onServerInit()}。
	 * <p>
	 * 若 {@code start()} 因任何原因失败，仍会收到配对的 {@link #afterServerStop()}。
	 */
	public void beforeServerStart() {
	}

	/**
	 * 命令链内 {@code OBSERVER} 阶段回调。我把它排在这里，是因为它要能读配置、又要早于扩展。
	 * <p>
	 * 时点：配置（{@code CONFIG}）与防重复启动（{@code GUARD}）已完成，
	 * 扩展（{@code EXTENSION}）与传输层（{@code TRANSPORT}）尚未启动 ——
	 * 所以这里能读配置、也适合为扩展准备外部资源（DB 连接池、RMI 通道等）。
	 * <p>
	 * <b>不要在这里向请求通道（actor）提交任务</b>：{@code REQUEST_LANE} 排在本阶段之后。
	 */
	public void onServerInit() {
	}

	/**
	 * 命令链逆序回滚到 {@code OBSERVER} 阶段时回调。我让它与 {@code onServerInit} 严格镜像。
	 * <p>
	 * 时点：传输层、消息处理器、请求通道、扩展都<b>已经拆完</b>，而配置尚未回滚 ——
	 * 与 {@link #onServerInit()} 严格镜像，用来释放那里申请的资源。
	 */
	public void onServerDestroy() {
	}

	/**
	 * 开始优雅停服时回调（链外·之前，P2-2，2026-12-07）。
	 * <p>
	 * <b>时点</b>：{@link com.zyd.game.engine.api.core.Command} 链<b>尚未回滚</b>，
	 * 但监听端口已经关闭（不再接受新连接），在途请求正在排空。
	 * 只有配置了宽限期（{@code engine.yaml} 的 {@code shutdownDrainTimeoutMS > 0}）才会调用 ——
	 * 默认 0 表示"立即停服"，那时不会多这一步。
	 * <p>
	 * <b>可以做什么</b>：向在线玩家广播停服公告、把"正在关闭"标志写进外部服务发现、
	 * 停止接入新的跨服/HTTP 请求。
	 * <p>
	 * <b>不要做什么</b>：不要在这里释放 {@link #onServerInit()} 申请的资源（那是
	 * {@link #onServerDestroy()} 的活，顺序在后面）；也不要假设"排空一定成功"——
	 * 超过宽限期后引擎会强制回滚。
	 * <p>
	 * <b>异常语义</b>：抛出的异常由关闭线程记 WARN 后继续（停服不能被一个观察者卡住）。
	 */
	public void onServerDraining() {
	}

	/**
	 * 整条命令链全部回滚之后回调（链外·之后）。我保证它与 {@code beforeServerStart} 成对，含启动失败路径。
	 * <p>
	 * 时点：所有组件都已拆掉，适合做"最后一步"的收尾（刷缓冲、关日志、退出上报）。
	 * 与 {@link #beforeServerStart()} 严格镜像，<b>包括启动失败那条路径</b>。
	 */
	public void afterServerStop() {
	}
}