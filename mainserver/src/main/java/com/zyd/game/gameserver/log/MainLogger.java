package com.zyd.game.gameserver.log;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 日志通道门面：<b>按「谁产生的」分通道，按「多严重」分级别</b>。
 *
 * <h2>两个维度，不要混成一个</h2>
 * 「用户相关 / 埋点 / 监控」回答的是<b>来源</b>：这条日志是哪个子系统产生的，决定它落到哪个文件；
 * 「错误 / 警告」回答的是<b>严重度</b>：这件事有多急，与来源正交 —— 用户通道里也会出错，
 * 系统通道里也会有告警。所以错误与警告<b>不设独立日志器名</b>，而是由 appender 按 level 过滤，
 * 从所有通道汇聚到 {@code error.log} / {@code warn.log}（配置见 {@code log4j2-prod.xml}）。
 *
 * <p>反例：若把「错误」做成一个 {@code .error} 日志器，用户登录失败就得在「.user」和「.error」
 * 之间二选一 —— 选前者则错误文件漏了它，选后者则用户日志漏了它，两个都要则同一条日志写两遍。
 * 正交的两个维度不能压成一个字段。
 *
 * <h2>通道清单</h2>
 * <ul>
 *   <li>{@link #userLog}（{@code .user}）—— <b>某个玩家发生了什么</b>：登录、登出、建号、踢人、存档收尾；</li>
 *   <li>{@link #behaviorLog}（{@code .behavior}）—— <b>埋点</b>：留存/漏斗/在线时长这类要拿去算的事件。
 *       注意：现有的登录/登出埋点走 {@code user.record} 的 {@code DbAsynWriter} <b>落库</b>，
 *       不经本通道；只有「库外还需要按行检索」的事件才写这里，否则同一件事会有两份；</li>
 *   <li>{@link #monitorLog}（{@code .monitor}）—— <b>周期指标</b>：每 N 秒一条、严格单行 logfmt
 *       （空格分隔的 {@code key=value}，见 {@code PlacementReport.summary}），不承载业务事件。
 *       健康时 INFO、异常时 WARN（见 {@code PlacementRuntime}）；</li>
 *   <li>{@link #defaultLog}（{@code .default}）—— <b>兜底</b>：启动、配置、DB、跨服、管理命令等
 *       不属于上面三类的运行期事实。</li>
 * </ul>
 *
 * <h2>为什么名字里带 {@code log} 而不是 {@code Logger}</h2>
 * 保持历史调用点（{@code MainLogger.defaultLog.info(...)}）不变，避免为一次通道拆分去改几十个文件；
 * 新增通道沿用同一命名。
 */
public final class MainLogger {

	private static final String packageName = MainLogger.class.getPackage().getName();

	/** 系统通道（兜底）：启动、配置、DB、跨服、管理命令。 */
	public static final Logger defaultLog = LoggerFactory.getLogger(packageName + ".default");

	/** 用户通道：玩家生命周期事件（登录/登出/建号/踢人/存档）。 */
	public static final Logger userLog = LoggerFactory.getLogger(packageName + ".user");

	/** 埋点通道：要拿去算留存/漏斗的行为事件（库外可按行检索的那种）。 */
	public static final Logger behaviorLog = LoggerFactory.getLogger(packageName + ".behavior");

	/** 监控通道：周期指标，单行 logfmt（{@code key=value}），不承载业务事件。 */
	public static final Logger monitorLog = LoggerFactory.getLogger(packageName + ".monitor");

	private MainLogger() {
	}
}