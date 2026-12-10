package com.zyd.game.gameserver.scheduler;

/**
 * 调度方式：一次性 / 固定延迟 / 固定频率。
 *
 * <p><b>语义差异（别混用）</b>：
 * <ul>
 *   <li>{@link #Once}：延迟 {@code delay} 后执行一次；{@code period} 不参与；</li>
 *   <li>{@link #WithFixedDelay}：上一轮<b>结束</b>后等 {@code period} 再跑下一轮 ——
 *       任务变慢时不会堆积（心跳、刷新类任务用它）；</li>
 *   <li>{@link #AtFixedRate}：按<b>计划时刻</b>每 {@code period} 跑一轮 ——
 *       任务变慢会追赶，可能连续执行（计数、采样类任务用它）。</li>
 * </ul>
 */
public enum ScheduleType {

    Once,

    WithFixedDelay,

    AtFixedRate
}
