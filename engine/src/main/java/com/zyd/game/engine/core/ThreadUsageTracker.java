package com.zyd.game.engine.core;
import com.zyd.game.engine.api.core.Command;
import com.zyd.game.engine.api.core.LifecycleStage;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.util.ArrayList;
import java.util.List;

import com.zyd.game.engine.api.log.EngineLogger;

/**
 * 线程使用跟踪器：启动时汇总"按<b>平台线程</b>数度量"的组件。
 *
 * <h2>它度量什么、不度量什么（2026-11-10 明确口径）</h2>
 * <b>度量</b>：本进程里"每个组件占了多少个<b>平台线程</b>" —— 用于回答"线程规模有多大"。
 * <p>
 * <b>不度量</b>：<b>并发上限</b>。这两件事在这个引擎里已经不是一回事：
 * <ul>
 *   <li>actor 的执行体是<b>虚拟线程</b>（不占平台线程），它的并发上限是"档位窗口
 *       （{@code Semaphore}）+ 模块额度"，读数入口是 {@code ActorRuntimeMonitor#snapshot()}
 *       与 {@code ActorRuntimeMonitor#modulePermitSnapshot()}；</li>
 *   <li>传输层的并发上限是<b>连接数</b>与 EventLoop 线程数，读数入口是 {@code TransportManager}。</li>
 * </ul>
 * 往这里注册"actor 用了几个线程"只会给出一个与真实并发无关的数字 ——
 * 现象是"运维看到线程数很小，以为还有很大余量"，而实际窗口/额度已经打满。
 *
 * <h2>为什么输出的第一行就写"不是并发上限"</h2>
 * 这行日志的读者是运维，而 {@code X use N thread(s)} 这种措辞天然会被读成"这个组件能并发 N 个"。
 * 判据：<b>一个数字如果会被读错，就必须在它旁边写清它是什么</b> —— 这比事后解释便宜。
 *
 * <h2>并发约定</h2>
 * 注册发生在启动期（单线程装配），{@code _executeOnce} 只在 OBSERVABILITY 阶段跑一次；
 * 内部列表不做同步（与其它 {@link Command} 一致：单次语义）。
 */
public class ThreadUsageTracker extends Command {

	private final List<ThreadUseRecord> threadUseRecordList = new ArrayList<>();

	@Override
	public LifecycleStage stage() {
		return LifecycleStage.OBSERVABILITY;
	}

	/**
	 * 登记一个"按平台线程数度量"的组件。
	 *
	 * @param name      组件名（同时是日志里的定位键，与线程名前缀保持一致便于对照）
	 * @param threadNum 它占用的<b>平台线程</b>数
	 */
	public void addThreadUseRecord(String name, int threadNum) {
		this.threadUseRecordList.add(new ThreadUseRecord(name, threadNum));
	}

	@Override
	protected void _executeOnce() throws Throwable {
		for (String line : summaryLines(threadUseRecordList, currentPlatformThreadCount())) {
			EngineLogger.defaultLog.info("<ThreadUsageTracker> {}", line);
		}
	}

	/**
	 * 当前 JVM 的<b>平台</b>线程数（虚拟线程不计入这个数）。
	 * <p>
	 * 取不到时返回 {@code -1} 而不是 0：0 会被读成"没有线程"，而"读不到"必须与"是零"区分开。
	 */
	static int currentPlatformThreadCount() {
		try {
			ThreadMXBean bean = ManagementFactory.getThreadMXBean();
			return bean == null ? -1 : bean.getThreadCount();
		} catch (RuntimeException e) {
			return -1;
		}
	}

	/**
	 * 把登记表渲染成要打印的行（<b>纯函数</b>，便于用例直接断言措辞与数量）。
	 * <p>
	 * 结构固定：① 口径声明 + JVM 平台线程总数；② 每个组件一行；③ 并发上限该去哪里看。
	 * 空表时也输出 ①③ —— "没有登记任何组件"不等于"没有线程"，更不等于"没有并发"。
	 *
	 * @param records       登记表（不可为 {@code null}）
	 * @param platformTotal JVM 当前平台线程数；{@code < 0} 表示读不到
	 * @return 要逐行打印的文本（不含日志器前缀）
	 */
	static List<String> summaryLines(List<ThreadUseRecord> records, int platformTotal) {
		List<String> lines = new ArrayList<>(records.size() + 2);
		lines.add("平台线程规模（这是线程数，不是并发上限）：JVM 当前平台线程 "
				+ (platformTotal < 0 ? "（读不到）" : String.valueOf(platformTotal))
				+ " 个，其中本引擎登记 " + records.size() + " 个组件");
		for (ThreadUseRecord record : records) {
			lines.add("  " + record.name + " = " + record.threadNum + " 个平台线程");
		}
		lines.add("并发上限请分别看：actor 档位窗口与模块额度（ActorRuntimeMonitor.snapshot() / modulePermitSnapshot()）、"
				+ "传输层连接数与 EventLoop 线程数（TransportManager）。"
				+ "actor 的执行体是虚拟线程，不占平台线程，因此这里的线程数与它的并发能力无关。");
		return lines;
	}

	@Override
	protected void _rollbackOnce() {
	}

	/**
	 * 一条登记。{@code name} 与 {@code threadNum} 都是启动期定死的只读值。
	 */
	static final class ThreadUseRecord {
		public final String name;
		public final int threadNum;

		ThreadUseRecord(String name, int threadNum) {
			this.name = name;
			this.threadNum = threadNum;
		}
	}

}