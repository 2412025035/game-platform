package com.zyd.game.gameserver.admin;

import com.zyd.game.engine.api.session.AdminRequestEvent;
import com.zyd.game.engine.handler.admin.AdminResultCode;
import com.zyd.game.gameserver.compat.AdminSupport;
import com.zyd.game.gameserver.config.ConfigCaches;
import com.zyd.game.gameserver.module.activity.config.ActivityConfigCaches;
import com.zyd.game.gameserver.monitor.EngineCounterSink;
import com.zyd.game.rpc.core.RpcMetrics;
import com.zyd.game.gameserver.user.UserService;
import com.zyd.game.gameserver.writebehind.FlushRuntime;

import java.util.Map;

/**
 * {@code print_info}：把「服务现在什么状况」拼成一段可读文本回给 GM 工具。
 *
 * <p><b>为什么计数走 {@link AdminSupport} 而不是直接读引擎</b>：这张表里有 4 项只有引擎知道，
 * 而两个引擎能给的项不一样（详见 {@code AdminSupport} 的类注释）。直接读外部门面的后果是
 * 自有引擎下这一整条命令 NPE —— 而它是运维在故障时最先敲的命令，正是最不该坏的那条。
 *
 * <p><b>{@code -1} 与 {@code n/a} 的含义</b>：表示「当前引擎没有这项统计」，不是「测得 0」。
 * 控制台里会带 {@code (n/a)} 后缀，避免被读成真实读数。外部引擎的 {@code sessionNewCount}
 * 是<b>硬编码 0</b>（反编译核对），它显示的 0 也不是实测值。
 *
 * <p><b>为什么不打印 userjob 的更多细节</b>：自有引擎的任务由会话 lane 承担，没有 worker 池；
 * 把「没有」写成 0 会让人以为 worker 全空闲。
 */
class AdminHandler_PrintInfo extends AdminHandler {

	/** 不可用读数的后缀（只在值 {@code < 0} 时出现）。 */
	private static final String UNAVAILABLE_SUFFIX = "(n/a)";

	public AdminHandler_PrintInfo(String description) {
		super(description);
	}

	@Override
	public void handleEvent(AdminRequestEvent event) {
		AdminSupport stats = support();
		StringBuilder sb = new StringBuilder(256).append('\n');
		//
		sb.append("userOnlineCount").append(':').append(UserService.instance.getOnlineUserCount()).append('\n');
		//
		appendCount(sb, "sessionNewCount", stats.newSessionCount());
		appendCount(sb, "sessionRegisteredCount", stats.registeredSessionCount());
		appendCount(sb, "sessionCloseCount", stats.closeSessionCount());
		//
		sb.append("threadActiveCount").append(':').append(Thread.activeCount()).append('\n');
		sb.append("runtimeFreeMemory").append(':').append(Runtime.getRuntime().freeMemory()).append('\n');
		sb.append("runtimeTotalMemory").append(':').append(Runtime.getRuntime().totalMemory()).append('\n');
		sb.append("runtimeMaxMemory").append(':').append(Runtime.getRuntime().maxMemory()).append('\n');
		appendCount(sb, "runtimeTransportUseDirectMemory", stats.usedDirectMemory());
		appendCount(sb, "runtimeTransportMaxDirectMemory", stats.maxDirectMemory());
		//
		sb.append("jobWorkersLoad").append(':').append(stats.jobWorkersLoad()).append('\n');
		// 配置热更状态：轮数不涨 = 周期任务停了；failures 涨 = 一直在失败（旧值仍可读）。
		sb.append("configReload").append(':').append(ConfigCaches.reloadStatus()).append('\n');
		// 活动配置（玩法配置版本 + 运营参数）与真配置分开报：它们启用与否互不影响，
		// 折成一行会让「没配库」与「刷新失败」看起来是同一件事。
		sb.append("activityConfig").append(':').append(ActivityConfigCaches.reloadStatus()).append('\n');
		// write-behind 各模块的节奏与积压：间隔是运营参数，改完值要能当场看到生效值；
		// pending 涨、failures 涨、lastFailure 有内容，就是「库出问题或间隔配得比写入慢」。
		sb.append("flush").append(':').append(FlushRuntime.status()).append('\n');
		// 计数器读数：调度器的四个指标在这里可见（外部监控栈退出后唯一的读数出口）。
		appendCounters(sb, EngineCounterSink.INSTANCE.snapshot(), EngineCounterSink.INSTANCE.droppedCount());
		// 跨进程调用：调用次数 / 失败（按 gRPC 状态码）/ 累计耗时，口径见 RpcMetrics。
		appendRpcCounters(sb, RpcMetrics.INSTANCE.snapshot());
		//
		sendAdminResponse(AdminResultCode.SUCCESS, sb.toString(), event.session);
	}

	/**
	 * 追加计数行：{@code counters.seriesCount:N} + 每个序列一行 {@code counters.<键路径>:值}。
	 *
	 * <p><b>为什么按序列逐行而不是一行拼接</b>：作业类型多的时候一行会到几 KB，
	 * GM 工具与日志都会截断；逐行还能直接 grep 某一个作业。
	 *
	 * <p><b>为什么 {@code dropped} 只在大于 0 时出现</b>：它是「异常状态」，正常部署里
	 * 一直显示 0 只会让运维习惯性忽略这一行；出现时说明序列超上限或键非法。
	 *
	 * <p>单独拆成包内可见的静态方法是为了能直接测格式（{@code AdminHandler} 的正文还依赖
	 * 引擎统计与在线用户单例，整条命令在单测里起不来）。
	 */
	static void appendCounters(StringBuilder sb, Map<String, Long> counters, long dropped) {
		sb.append("counters.seriesCount").append(':').append(counters.size()).append('\n');
		for (Map.Entry<String, Long> entry : counters.entrySet()) {
			sb.append("counters.").append(entry.getKey()).append(':').append(entry.getValue()).append('\n');
		}
		if (dropped > 0) {
			sb.append("counters.dropped").append(':').append(dropped).append('\n');
		}
	}

	/**
	 * 追加跨进程调用的计数行：{@code rpc.seriesCount:N} + 每个序列一行 {@code rpc.<键路径>:值}。
	 *
	 * <p>口径见 {@link RpcMetrics}：{@code Rpc|Call|<服务>/<方法>} 是调用数，
	 * {@code Rpc|CallFailed|<服务>/<方法>|<状态码>} 是失败数，{@code Rpc|CallLatencyMs|...} 是累计毫秒。
	 * 与 {@code counters.*} 分行而不是混在一起：前者是业务调度指标，后者是跨进程链路，
	 * 排查时读的人不同。
	 */
	static void appendRpcCounters(StringBuilder sb, Map<String, Long> counters) {
		sb.append("rpc.seriesCount").append(':').append(counters.size()).append('\n');
		for (Map.Entry<String, Long> entry : counters.entrySet()) {
			sb.append("rpc.").append(entry.getKey()).append(':').append(entry.getValue()).append('\n');
		}
	}

	/**
	 * 打印一项可能「没有」的读数。
	 *
	 * <p>为什么负数要带后缀：{@code sessionRegisteredCount:-1} 看起来像「会话数是负的」，
	 * 而运维读这张表时不会去翻代码确认 {@code -1} 是什么约定。
	 */
	private static void appendCount(StringBuilder sb, String key, long value) {
		sb.append(key).append(':').append(value);
		if (value < 0) {
			sb.append(UNAVAILABLE_SUFFIX);
		}
		sb.append('\n');
	}
}
