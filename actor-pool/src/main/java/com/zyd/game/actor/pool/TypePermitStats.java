package com.zyd.game.actor.pool;

import com.zyd.game.actor.pool.internal.TypePermitGate;

/**
 * 单个 actorType 的 cap 快照（<b>只读观测出口</b>）。我把"额度、在用、被拒次数"放在一起，读的人不必再拼。
 * <p>
 * 为什么单独一个类型：调窗口时最常问的三个问题都需要它，而它们过去都答不出来 ——
 * <ul>
 *   <li>"这个 actorType 配了多少 cap、这个数字是哪来的"：{@code cap}（逐字生效的实际值）
 *       与 {@code permitSource}。两者必须一起看 —— 同样是 {@code permit=128}，
 *       {@code code(<constructor>)} / {@code config(<Type>)} 表示 cap 来源，{@code lane} 表示
 *       "还没按类型单独配过、跟着 lane 默认值走"，后者才是"该给它定值"的信号。
 *       只报数字不报来源，看的人会把"没配过"误读成"配好了"；</li>
 *   <li>"额度到底在拦还是没拦住"：{@code deniedAcquires} 是<b>精确</b>答案 ——
 *       它只在拿不到额度时 +1，所以两次采样之间增加 N 次就等于"被额度挡回去 N 次"。
 *       只看 {@code inFlight} 快照分不清"这个类型只是忙"和"它被额度限制住了"；
 *       而 {@code peakInFlight} 补上另一半：它回答"这个类型这段时间<b>最多</b>同时用到几个 cap"，
 *       是"额度该配多大"的直接依据（见 {@link TypePermitGate} 的类注释）；</li>
 *   <li>"类型之间是否互相挤占"：{@code inFlight} 只统计本类型占用的 cap，
 *       各类型之和不等于窗口（窗口是另一道闸门），两者一起看才能判断是谁在等谁。</li>
 * </ul>
 * 采集方式：{@link ActorRuntimeMonitor#typePermitSnapshot()}，纯数据、不持有内部引用。
 *
 * @param actorType           actorType 名（与 {@code ActorTypeEntry} 登记的一致）
 * @param lane                该类型所属 lane
 * @param cap                 实际生效的 cap（该类型配置的值，逐字生效）
 * @param permitSource        实际 cap 来源：{@code code(<constructor>)}、{@code config(<Type>)}；
 *                            共享 lane 且没有 gate 时不会产生本快照
 *                            （即这个类型<b>还没按类型单独配过</b>）
 * @param inFlight            当前被本类型占用的 cap 数（= 额度 - 可用）；<b>瞬时值</b>
 * @param peakInFlight        自上次上报以来本类型用到的最高在管数（区间高水位）；
 *                            区间由 {@code TypePermitReporter} 的周期界定，上报后清零
 * @param usagePercent        {@code inFlight / cap} 的百分比（便于阈值判断）
 * @param deniedAcquires      累计"拿不到额度被挡回去"的次数（只增；0 = 从未被额度拦住）
 */
public record TypePermitStats(
        String actorType,
        ActorLane lane,
        int cap,
        String permitSource,
        int inFlight,
        int peakInFlight,
        int usagePercent,
        long deniedAcquires
) {
    /**
     * 一行摘要。带 denied（精确计数）：只看 usage 分不清「忙」和「被 cap 限制住」。
     */
    public String summary() {
        return "actorType=" + actorType
                + ", lane=" + lane
                + ", cap=" + cap
                + ", source=" + permitSource
                + ", inFlight=" + inFlight
                + ", peak=" + peakInFlight
                + ", usage=" + usagePercent + "%"
                + ", denied=" + deniedAcquires;
    }
}