/**
 * 引擎的可观测出口（{@link com.zyd.game.engine.api.metrics.EngineMetrics}）。
 *
 * <p>
 * <b>依赖方向</b>：本包只依赖 JDK，不依赖任何监控库 —— "监控库依赖本接口"，不是反过来。
 * 这样 {@code engine} 可以保持零监控依赖，而部署方想接 Micrometer / Prometheus 时
 * 只需在自己的模块里实现这个接口并注册。
 *
 * <p>
 * <b>边界</b>：这里只定义"回调什么"，不定义"怎么聚合、怎么导出"。
 * 采样、分位、标签映射都留给实现方 —— 引擎不该替部署方决定监控栈。
 */
package com.zyd.game.engine.api.metrics;
