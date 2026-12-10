/**
 * 监控：计数上报出口。
 *
 * <p><b>定位</b>：把「引擎/调度器想上报的东西」接到本工程的计数通道上。
 * {@link EngineCounterSink} 是唯一的计数出口（<b>永不抛</b>，失败计入 {@code dropped} 并丢弃）。
 * 外部监控栈（{@code MonitorSingletonHolder} / {@code KuMonitorFacade}）已于 2026-11-19 退出，
 * 「有没有装配」这个问题不再存在 —— 本工程只有自有计数出口。
 *
 * <p><b>读数出口（2026-11-23 起）</b>：计数在进程内按「键路径」聚合，由 GM {@code print_info}
 * 的 {@code counters.*} 行读取（{@code counters.seriesCount} + 每序列一行 + 丢弃过时的
 * {@code counters.dropped}）。这就是当前的指标后端；接外部后端时只改 {@link EngineCounterSink}，
 * 调用点不动。序列数有上限（默认 256），作业类型被拼成无限多时不会变成内存泄漏。
 *
 * <p><b>依赖方向</b>（实测）：依赖 {@code log}。
 *
 * <p><b>必须知道的边界</b>：
 * <ul>
 *   <li><b>计数出口必须吞异常</b>：监控是观测，不是业务；后端不可用时不能让 DB 调用或调度停摆。
 *       失败只打一条 WARN（带异常消息，不打堆栈 —— 自有引擎下这是预期状态）；</li>
 *   <li>统计上报走日志框架（异步 appender），<b>不要</b>用 {@code System.out.println} ——
 *       报告出口与日志出口是两条通道，混在一起会让表格错位、结论里掺进时间戳前缀；</li>
 *   <li>新增上报项要能被关掉（配置键）或至少成本可忽略：它跑在调度线程上，卡住会拖慢同线程的其它任务。</li>
 * </ul>
 */
package com.zyd.game.gameserver.monitor;
