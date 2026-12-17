/**
 * 监控：计数上报出口。
 *
 * <p><b>定位</b>：把「引擎/调度器想上报的东西」接到本工程的计数通道上。
 * {@link EngineCounterSink} 是唯一的计数出口（<b>永不抛</b>，失败计入 {@code dropped} 并丢弃）。
 * 外部监控栈（{@code MonitorSingletonHolder} / {@code KuMonitorFacade}）已于 2026-11-19 退出，
 * 「有没有装配」这个问题不再存在 —— 本工程只有自有计数出口。
 *
 * <p><b>两个读数出口（2026-12-17 起）</b>：
 * <ul>
 *   <li>GM {@code print_info} 的 {@code counters.*} 行：进程内键路径聚合，格式保持不变；</li>
 *   <li>Prometheus：配置 {@code metrics.port} 后由 {@link MetricsHttpServer} 暴露
 *       {@code GET /metrics}。{@link LegacySeriesBridge} 在抓取前把自有键路径映射成
 *       带标签的 Micrometer 指标；{@link MicrometerEngineMetrics} 把 {@code EngineMetrics}
 *       的帧/会话/压缩回调接入同一 registry；{@link MetricsRuntime} 统一持有生命周期。</li>
 * </ul>
 * 未配置端口时 Prometheus 出口完全不启动，行为与只有 GM 通道时一致。
 * 序列数有上限（默认 256），作业类型被拼成无限多时不会变成内存泄漏；
 * Prometheus 标签同样禁止使用用户/请求级唯一值。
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
