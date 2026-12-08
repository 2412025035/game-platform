package com.zyd.game.engine.session;

import com.zyd.game.engine.api.core.Command;
import com.zyd.game.engine.api.core.LifecycleStage;
import com.zyd.game.engine.api.log.EngineLogger;
import com.zyd.game.engine.api.log.LogContext;
import com.zyd.game.engine.core.ThreadUsageTracker;
import com.zyd.game.engine.api.constants.ConfigConst;

import java.util.concurrent.*;

/**
 * 会话定时调度器，基于 {@link ScheduledExecutorService} 提供定时/周期任务调度能力。
 * <p>
 * 用于：
 * <ul>
 *   <li>会话状态检查（验证超时、空闲踢出等）</li>
 *   <li>延迟关闭会话</li>
 *   <li>其他需要定时执行的服务器任务</li>
 * </ul>
 * <p>
 * 作为 {@link Command} 参与服务器生命周期，关闭时 shutdownNow 并等待终止。
 */
class SessionScheduler extends Command {

	/**
	 * 调度线程名 —— <b>同时也是</b> {@code ThreadUsageTracker} 的记账名。
	 *
	 * <p>
	 * <b>为什么是一个常量而不是两处字面量</b>：线程名与记账名必须是同一个字符串，
	 * 否则启动日志里"某组件用了几个线程"就对不上 jstack 里看到的线程
	 * （现象是"日志说有一个调度线程，jstack 里找不到它"）。两处字面量迟早漂移。
	 *
	 * <p>
	 * 命名风格 {@code <模块>-<用途>}，与 actor 的 {@code actor-module-permit-reporter} 一致；
	 * 历史上前缀是外部的产品名 {@code MS-}，与自有代码无关。
	 */
	public static final String THREAD_NAME = "engine-session-scheduler";

	private final ThreadUsageTracker threadTrack;
	private ScheduledExecutorService ses = null;

	/**
	 * @param threadTrack 线程记账表（启动日志里"谁用了几个线程"的唯一来源）。
	 *                    <b>这里只依赖它、不依赖 {@code GameServerEngine}</b>：本类要的东西
	 *                    只有"线程名 + 记账"两样，收窄之后用例不必先
	 *                    {@code new GameServerEngine()}（那会拉起整套配置与传输层，
	 *                    见 {@code SessionSchedulerTest}）。
	 */
	SessionScheduler(ThreadUsageTracker threadTrack) {
		this.threadTrack = threadTrack;
	}

	/**
	 * 会话调度器属于传输层阶段。
	 * <p>
	 * 它不由命令链调度：{@link SessionManager} 在启动时手工调用 {@code sessionScheduler.execute()}。
	 * 这里返回的阶段只用于表达"它属于哪一批资源"。
	 */
	@Override
	public LifecycleStage stage() {
		return LifecycleStage.TRANSPORT;
	}

	@Override
	protected void _executeOnce() throws Throwable {
		if (ses == null) {
			threadTrack.addThreadUseRecord(THREAD_NAME, 1);
			// 一般做的事情即时性要求不高，所以一个线程即可
			ses = Executors.newScheduledThreadPool(1, new ThreadFactory() {
				@Override
				public Thread newThread(Runnable r) {
					Thread t = new Thread(r, THREAD_NAME);
					if (t.isDaemon())
						t.setDaemon(false);
					if (t.getPriority() != Thread.NORM_PRIORITY)
						t.setPriority(Thread.NORM_PRIORITY);
					return t;
				}
			});
		}
	}

	@Override
	protected void _rollbackOnce() {
		if (ses != null) {
			ses.shutdownNow();
			try {
				ses.awaitTermination(ConfigConst.SESSION_SCHEDULER_SHUTDOWN_AWATI_TIMEOUT_MS, TimeUnit.MILLISECONDS);
			} catch (InterruptedException e) {
				// 恢复中断标志，理由同 TransportEventLoopGroups.shutdownOne
				// （关组/关监听这类"等在关闭上"的步骤都不能吞中断）
				Thread.currentThread().interrupt();
				EngineLogger.shutdownLog.warn("<SessionScheduler> interrupted while awaiting termination", e);
			}
		}
	}

    public ScheduledFuture<?> schedule(SessionScheduleCommand command) {
        // 定时任务在调度线程上跑：把提交方的关联字段带过去（延迟关闭要能追到"哪个请求触发的"）。
        // 顺带也防了另一种泄漏：任务体若自己设了字段又不还原，下一轮会被这里还原掉。
        Runnable task = LogContext.wrap(command);
		switch (command.type) {
		case Once:
            return ses.schedule(task, command.initialDelay, command.unit);
		case WithFixedDelay:
            return ses.scheduleWithFixedDelay(task, command.initialDelay, command.period, command.unit);
		case AtFixedRate:
            return ses.scheduleAtFixedRate(task, command.initialDelay, command.period, command.unit);
		default:
			throw new UnsupportedOperationException("unsupported type:" + command.type);
		}
	}

	public enum SessionScheduleType {
		Once, WithFixedDelay, AtFixedRate,
	}

	public static class SessionScheduleCommand implements Runnable {
		private final SessionScheduleType type;
		private final Runnable runnable;
		private final long initialDelay;
		private final long period;
		private final TimeUnit unit;

		public SessionScheduleCommand(SessionScheduleType type, Runnable runnable, long initialDelay, long period, TimeUnit unit) {
			super();
			this.type = type;
			this.runnable = runnable;
			this.initialDelay = initialDelay;
			this.period = period;
			this.unit = unit;
		}

		@Override
		public void run() {
			try {
				runnable.run();
			} catch (Throwable t) {
				EngineLogger.defaultLog.error("<SessionScheduleCommand> do run error. ", t);
			}
		}

	}

}