package com.zyd.game.engine.api.log;

import org.slf4j.MDC;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 日志链路上下文：我把"这条日志属于哪次请求 / 哪个会话"串起来，供日志收集端按字段聚合。
 *
 * <p>
 * <b>定位</b>：我把它放在 {@link EngineLogger} 旁边，同属本模块<b>最低层</b>（只依赖 slf4j）——
 * 谁都可以用它，它不依赖本模块的其它包。
 *
 * <p>
 * <b>我要解决的问题</b>：引擎里一次业务请求会跨三次线程 —— Netty IO 线程（收包、分帧）→
 * 会话串行通道（actor 虚拟线程，跑业务）→ 其间提交的定时任务与会话事件（调度线程、actor 线程）。
 * 日志收集端拿到的只是一堆按时间排好的行，<b>没有关联字段就无法回答"这个玩家这次登录到底发生了什么"</b>。
 * 所以关联字段必须由引擎在<b>跨线程的那几跳</b>上显式带过去，而不是等接收集时再补。
 *
 * <p>
 * <b>我为什么不用 {@code InheritableThreadLocal}</b>：业务跑在 actor 的虚拟线程上，
 * 虚拟线程<b>不继承</b>线程局部变量（JEP 444），平台线程池里的线程更是"谁先跑谁留值"。
 * 所以只能"提交时捕获 → 执行前恢复 → 执行后还原"，这就是 {@link #wrap(Runnable)}。
 *
 * <p>
 * <b>我为什么自带 ThreadLocal 而不直接读 {@link MDC}</b>：MDC 是否可用由<b>绑定</b>决定。
 * 实测（2026-10-14，{@code MdcProbe} 探针）{@code slf4j-simple 1.7.36} —— 也就是本模块用例的绑定 ——
 * 提供的是 {@code org.slf4j.helpers.NOPMDCAdapter}：{@code MDC.put} 不生效、{@code MDC.get} 恒为 null。
 * 若把 MDC 当真相，同一份代码在 log4j2 下正常、在 slf4j-simple 下<b>静默失效</b>，而用例也测不出来。
 * 因此本类的设计是：<b>自己的 ThreadLocal 是真相，MDC 只是镜像</b>（镜像给消费方的 layout 用）。
 *
 * <p>
 * <b>字段名我按契约对待</b>（与 {@link EngineLogger#LOGGER_NAME_PREFIX} 同级：改了会让对方静默失效）：
 * <ul>
 *   <li>{@value #TRACE_ID} —— 一次入站消息一个，跨线程跟随；</li>
 *   <li>{@value #SESSION_KEY} —— 会话主键（{@code SessionIdentifier.getSessionIdKey()}）；</li>
 *   <li>{@value #MSG_TYPE} —— 入站消息类型（协议层那 1 字节）。</li>
 * </ul>
 * 消费方的 layout 按这些名字取值，例如 log4j2：
 * {@code <PatternLayout pattern="%d %-5level [%X{traceId}] [%X{sessionKey}] %logger{36} - %msg%n"/>}；
 * logback 同理（{@code %X{traceId}}）。{@code LogContextTest} 把这三个字面量钉住，
 * 改名必须先改那条用例（等于一次显式决定）。
 *
 * <p>
 * <b>并发约定</b>：我把所有方法都做成<b>线程局部</b>的，可任意并发调用，不共享可变状态；
 * {@link Snapshot} 是不可变值对象。{@link #wrap(Runnable)} 在<b>提交任务的线程</b>上捕获，
 * 在任务执行线程上恢复，执行完再还原该线程原本的值 —— 所以复用的线程不会串味
 * （既不会把上一个请求的字段留给下一个请求，也不会把任务里新设的字段留在工作线程上）。
 *
 * <p>
 * <b>已知边界（我先把话说清，别高估）</b>：
 * <ul>
 *   <li><b>不跨进程</b>：协议头是 {@code [4字节长度][1字节类型][消息体]}，没有放 traceId 的位置。
 *       要跨服务透传得先改协议；本轮只保证<b>进程内</b>链路完整。</li>
 *   <li><b>不保证 MDC 镜像可用</b>：绑定不支持时镜像静默无效（进程内关联仍生效）。
 *       这个"静默"由启动期的 {@link #isMdcMirrorUsable()} 探针一次性暴露（见 {@code LoggingCommand}）。</li>
 *   <li><b>业务侧直接写 {@link MDC} 的键会被下一次还原清掉</b>：扩展字段请走 {@link #put}。</li>
 * </ul>
 */
public final class LogContext {

	/** 一次入站消息一个的链路 id（我把它当契约字段名，改名要先改用例）。 */
	public static final String TRACE_ID = "traceId";
	/** 会话主键。我同样按契约字段对待：收集端靠它把同一个玩家的日志聚到一起。 */
	public static final String SESSION_KEY = "sessionKey";
	/** 入站消息类型。我直接取协议层那 1 字节，不另做映射，免得两边对不上。 */
	public static final String MSG_TYPE = "msgType";

	/** MDC 可用性探针用的键名。我特意不把它列进契约：探完就删，不留给收集端。 */
	private static final String MDC_PROBE_KEY = "logContextProbe";

	/** 当前线程的字段表；我用空表表示"这个线程上没有链路上下文"，而不是用 null。 */
	private static final ThreadLocal<Map<String, String>> CURRENT = new ThreadLocal<Map<String, String>>() {
		@Override
		protected Map<String, String> initialValue() {
			return Collections.emptyMap();
		}
	};

	/**
	 * 本进程的 traceId 前缀（4 位十六进制）。
	 * <p>
	 * 我为什么不用纯计数器：多台机器/多个进程的日志汇总到同一个收集端时，纯计数器会大量撞号，
	 * 而"日志里有没有带主机名"取决于收集端的配置 —— 不能指望它。加一段进程随机前缀后，
	 * 即使只按 traceId 文本聚合，也不会把两个进程的请求串成一条。
	 */
	private static final String INSTANCE_TAG = String.format("%04x",
			ThreadLocalRandom.current().nextInt(0x10000));

	private static final AtomicLong TRACE_SEQ = new AtomicLong();

	private LogContext() {
	}

	/**
	 * 一次调用前的字段表快照，用于还原。不可变。
	 * <p>
	 * 我把它做成不透明令牌：要读当前值请用 {@link LogContext#get(String)}。
	 */
	public static final class Snapshot {

		private final Map<String, String> values;

		private Snapshot(Map<String, String> values) {
			this.values = values;
		}
	}

	/**
	 * 开启一条链路：生成新的 {@link #TRACE_ID}，并写入会话键与消息类型。
	 * <p>
	 * <b>调用点</b>：我要求它在入站消息的入口（{@code AbstractInboundHandler#processOneMessage}）调用，
	 * 且必须在 {@code finally} 里 {@link #restore(Snapshot)} —— IO 线程是复用的，
	 * 不还原就会让下一个连接的消息带上这个连接的会话键。
	 *
	 * @param sessionIdKey 会话主键
	 * @param msgType      入站消息类型
	 * @return 还原令牌
	 */
	public static Snapshot openTrace(int sessionIdKey, int msgType) {
		Map<String, String> next = new HashMap<String, String>();
		next.put(TRACE_ID, INSTANCE_TAG + String.format("%08x", TRACE_SEQ.incrementAndGet()));
		next.put(SESSION_KEY, String.valueOf(sessionIdKey));
		next.put(MSG_TYPE, String.valueOf(msgType));
		return apply(next);
	}

	/**
	 * 只设置会话键（保留当前已有的 traceId 等字段）。
	 * <p>
	 * <b>调用点</b>：我把它用在由定时器驱动、并非某次入站消息触发的按会话动作上
	 * （空闲检测、延迟关闭）—— 这些路径没有 traceId，但<b>必须有会话键</b>，
	 * 否则"某个玩家被踢下线"在收集端查不出是谁。
	 *
	 * @param sessionIdKey 会话主键
	 * @return 还原令牌
	 */
	public static Snapshot setSession(int sessionIdKey) {
		return put(SESSION_KEY, String.valueOf(sessionIdKey));
	}

	/**
	 * 设置一个自定义字段（给扩展层用：{@code userId} / {@code roleId} / 地图号……）。
	 * <p>
	 * 我不解释这些键，但会把它们和契约字段一起跨线程带过去 —— 所以扩展只要在
	 * 处理请求时 {@code put} 一次，后续同一链路的所有日志（含异步段）都带得上。
	 *
	 * @param key   字段名（不得为 null 或空串）
	 * @param value 字段值（不得为 null；要清空请用 {@link #restore(Snapshot)} 还原）
	 * @return 还原令牌
	 */
	public static Snapshot put(String key, String value) {
		if (key == null || key.isEmpty()) {
			throw new IllegalArgumentException("LogContext 字段名不得为 null 或空串");
		}
		if (value == null) {
			throw new IllegalArgumentException("LogContext 字段值不得为 null（键=" + key + "）");
		}
		Map<String, String> next = new HashMap<String, String>(CURRENT.get());
		next.put(key, value);
		return apply(next);
	}

	/**
	 * 读当前线程上的字段值；没有该字段时返回 {@code null}。
	 * <p>
	 * 我把它留给扩展层拼审计记录、也给用例断言用 —— 引擎内部不靠它做分支判断
	 * （链路字段只影响日志，不影响行为）。
	 */
	public static String get(String key) {
		return CURRENT.get().get(key);
	}

	/** 捕获当前线程的字段表。这是我给 {@link #wrap} 留的显式版：自己管理的线程要手动捕获/还原。 */
	public static Snapshot snapshot() {
		return new Snapshot(CURRENT.get());
	}

	/**
	 * 还原到快照状态。我要求调用方用 {@code finally} 包住，否则复用的线程会带着上一条请求的字段。
	 *
	 * @param snapshot 必须是本类返回的令牌（{@link #openTrace} / {@link #setSession} /
	 *                 {@link #put} / {@link #snapshot()}），不得为 null
	 */
	public static void restore(Snapshot snapshot) {
		apply(snapshot.values);
	}

	/**
	 * 把当前线程的字段<b>打包</b>成一个任务，供跨线程执行 —— 异步边界只在这一处统一处理。
	 * <p>
	 * <b>我为什么要求必须在提交方调用</b>：捕获发生在<b>调用本方法的线程</b>上。
	 * 写成 {@code new Thread(() -> { LogContext.snapshot(); ... })} 是错的 ——
	 * 那时已经在新线程上了，捕获到的是空表。
	 *
	 * @param task 任务体
	 * @return 带字段的任务；在原线程上执行它也不会出错（等价于先恢复再还原）
	 */
	public static Runnable wrap(final Runnable task) {
		final Snapshot captured = snapshot();
		return new Runnable() {
			@Override
			public void run() {
				Snapshot previous = apply(captured.values);
				try {
					task.run();
				} finally {
					restore(previous);
				}
			}
		};
	}

	/**
	 * MDC 镜像是否真的可用（一次性探针）。
	 * <p>
	 * <b>我为什么要一个探针</b>：镜像失败是<b>静默</b>的 —— 日志照样输出，只是收集端按
	 * {@code %X{traceId}} 取到空值，看起来像"引擎没打字段"。探针把这件事变成启动期一条 WARN。
	 * <p>
	 * <b>它不影响本类语义</b>：探针为 false 时进程内关联（{@link #get}）仍然完全可用，
	 * 只是消费方的 layout 取不到值。已知 false 的绑定：{@code slf4j-simple}（NOPMDCAdapter）。
	 */
	public static boolean isMdcMirrorUsable() {
		try {
			MDC.put(MDC_PROBE_KEY, "1");
			return "1".equals(MDC.get(MDC_PROBE_KEY));
		} catch (Throwable t) {
			return false;
		} finally {
			try {
				MDC.remove(MDC_PROBE_KEY);
			} catch (Throwable ignore) {
				// 我不管探针的清理失败：这个键不是契约字段，且下一次探针会覆盖它
			}
		}
	}

	/**
	 * 切换当前线程的字段表，并同步 MDC 镜像（我把它做成所有写入口的唯一落点）。
	 *
	 * @return 切换前的快照（还原令牌）
	 */
	private static Snapshot apply(Map<String, String> next) {
		Map<String, String> previous = CURRENT.get();
		Map<String, String> copy = next.isEmpty() ? Collections.<String, String>emptyMap()
				: Collections.unmodifiableMap(new HashMap<String, String>(next));
		CURRENT.set(copy);
		mirrorToMdc(previous, copy);
		return new Snapshot(previous);
	}

	/**
	 * 把字段表同步到 MDC。
	 * <p>
	 * 我先删掉"上一份有、这一份没有"的键：不删的话 MDC 会残留上一个请求的值
	 * （MDC 是第三方实现的 map，本类无法整体替换，只能按键增删）。
	 * <p>
	 * 我在异常处吞掉是<b>刻意</b>的：镜像只是给收集端看的，不能让一个坏绑定
	 * 把业务请求打挂。它的"失败可见性"由启动期的 {@link #isMdcMirrorUsable()} 承担。
	 */
	private static void mirrorToMdc(Map<String, String> previous, Map<String, String> next) {
		try {
			for (String key : previous.keySet()) {
				if (!next.containsKey(key)) {
					MDC.remove(key);
				}
			}
			for (Map.Entry<String, String> entry : next.entrySet()) {
				MDC.put(entry.getKey(), entry.getValue());
			}
		} catch (Throwable ignore) {
			// 见本方法 javadoc：我允许镜像失败不影响业务，可用性由启动探针暴露
		}
	}
}