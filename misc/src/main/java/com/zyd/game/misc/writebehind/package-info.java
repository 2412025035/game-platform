/**
 * <b>通用的「攒内存 + 批量落库」抽象</b>：多个小模块按各自的频度刷库，节奏可热改。
 *
 * <p><b>解决的问题</b>：每个模块各写一份「定时刷 + 失败重试 + 关服刷一次」的结果是 ——
 * 节奏各自硬编码、失败各有各的日志格式、关服兜底有的模块有、有的没有，而运维要按同一套判据看它们。
 *
 * <p><b>三层结构</b>：
 * <ul>
 *   <li>{@link FlushTarget} —— 模块实现它：多少条待落库、怎么刷、怎么快照/放回；</li>
 *   <li>{@link FlushRegistry} —— 固定节拍驱动所有模块，记失败与积压，关服时带重试地排空；</li>
 *   <li>{@link FlushSpill} —— 关服排空失败时把待落库内容落盘，下次启动补写。</li>
 * </ul>
 *
 * <p><b>频度是参数</b>：每个模块的间隔是 {@code config_param} 里的一行
 * （{@code <模块名>.flushIntervalMs}），默认值由模块自己给（= 引入参数之前的行为），
 * 越界夹住、坏值降级 —— 口径见 {@link FlushPolicy}。
 *
 * <p><b>边界</b>：本包<b>不依赖日志实现</b>（{@code misc} 的既有约定），
 * 只产出 {@link FlushNotice}，由宿主的组合根决定 INFO 还是 WARN；
 * 也<b>不依赖调度器</b>，只暴露 {@link FlushRegistry#tick()}，由宿主按 {@link FlushRegistry#TICK_MS}
 * 注册周期任务（与 {@code misc.config.ReloadScheduler} 同一套端口思路）。
 */
package com.zyd.game.misc.writebehind;
