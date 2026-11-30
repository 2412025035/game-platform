package com.zyd.game.actor.pool;

import com.zyd.game.actor.pool.internal.ModulePermitGate;
import com.zyd.game.actor.pool.internal.ModulePermitReporter;

/**
 * 单个模块的并发额度快照（<b>只读观测出口</b>）。我把"额度、在用、被拒次数"放在一起，读的人不必再拼。
 * <p>
 * 为什么单独一个类型：调窗口时最常问的三个问题都需要它，而它们过去都答不出来 ——
 * <ul>
 *   <li>"这个模块配了多少额度、这个数字是哪来的"：{@code maxConcurrentTasks}（逐字生效的实际值）
 *       与 {@code permitSource}。两者必须一起看 —— 同样是 {@code permit=128}，
 *       {@code override(<Module>)} 表示"已经特意调过"，{@code default(Common)} 表示
 *       "还没按模块调过、跟着全局默认值走"，后者才是"该给它定值"的信号。
 *       只报数字不报来源，看的人会把"没配过"误读成"配好了"；</li>
 *   <li>"额度到底在拦还是没拦住"：{@code deniedAcquires} 是<b>精确</b>答案 ——
 *       它只在拿不到额度时 +1，所以两次采样之间增加 N 次就等于"被额度挡回去 N 次"。
 *       只看 {@code inFlight} 快照分不清"这个模块只是忙"和"它被额度限制住了"；
 *       而 {@code peakInFlight} 补上另一半：它回答"这个模块这段时间<b>最多</b>同时用到几个额度"，
 *       是"额度该配多大"的直接依据（见 {@link ModulePermitGate} 的类注释）；</li>
 *   <li>"模块之间是否互相挤占"：{@code inFlight} 只统计本模块占用的额度，
 *       各模块之和不等于窗口（窗口是另一道闸门），两者一起看才能判断是谁在等谁。</li>
 * </ul>
 * 采集方式：{@link ActorRuntimeMonitor#modulePermitSnapshot()}，纯数据、不持有内部引用。
 *
 * @param module              模块名（与 {@code ModuleActorEntry} 登记的一致）
 * @param profile             该模块所属 runtime 档位
 * @param maxConcurrentTasks  实际生效的额度（模块配置的值，逐字生效）
 * @param permitSource        这个额度的来源：{@code override(<Module>)} 表示被 {@code <Module>} 特意覆盖，
 *                            {@code default(Common)} 表示跟着 {@code Common.moduleMaxConcurrentTasks} 走
 *                            （即这个模块<b>还没按模块调过</b>）
 * @param inFlight            当前被本模块占用的额度数（= 额度 - 可用）；<b>瞬时值</b>
 * @param peakInFlight        自上次上报以来本模块用到的最高在管数（区间高水位）；
 *                            区间由 {@code ModulePermitReporter} 的周期界定，上报后清零
 * @param usagePercent        {@code inFlight / maxConcurrentTasks} 的百分比（便于阈值判断）
 * @param deniedAcquires      累计"拿不到额度被挡回去"的次数（只增；0 = 从未被额度拦住）
 */
public record ModulePermitStats(
        String module,
        ActorRuntimeProfile profile,
        int maxConcurrentTasks,
        String permitSource,
        int inFlight,
        int peakInFlight,
        int usagePercent,
        long deniedAcquires
) {
    /**
     * 一行摘要。我让它带 denied（精确计数）：只看 usage 分不清"忙"和"被额度限制住"。
     */
    public String summary() {
        return "module=" + module
                + ", profile=" + profile
                + ", permit=" + maxConcurrentTasks
                + ", source=" + permitSource
                + ", inFlight=" + inFlight
                + ", peak=" + peakInFlight
                + ", usage=" + usagePercent + "%"
                + ", denied=" + deniedAcquires;
    }
}