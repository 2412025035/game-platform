package com.zyd.game.actor.pool;

/**
 * 一次<b>lane 窗口扩容</b>的既成事实（不可变快照）。它同时是日志的内容与监听器的入参 ——
 * 两条出口共用一份字段，避免「日志说扩到 128、库里写的是 96」这种对不上的情况。
 * <p>
 * <b>谁会产生它</b>：{@code TypePermitReporter} 的每次周期上报中，某类型本周期
 * {@code denied > 0} 且该类型声明了 {@link ActorPermitExpansionPolicy} 时
 * （见 {@code ActorManager#tryExpandLaneWindow}）。
 * <p>
 * <b>为什么扩的是 lane 窗口而不是类型 cap</b>：window 是 lane 的唯一上限，扩容它才有意义；
 * cap 是「热点限流」，扩容它等于取消限流。需要更多容量的类型，正确做法是调大 cap（配置）
 * 或换 lane（改代码）。
 * <p>
 * <b>为什么带上 {@code deniedInWindow}</b>：{@code fromWindow -> toWindow} 只说「变了」，
 * 而「为什么变」必须能回看 —— 判据只有一条：本周期确实有 N 次拿不到额度。
 * <p>
 * <b>{@code toWindow} 可能小于 {@code policy.nextPermit(fromWindow)}</b>：扩容被
 * {@code windowMax}（默认 {@code window × 4}）夹住时会取较小值。这正是要把它记录下来的原因 ——
 * 被夹住意味着「已经到硬上限」，再想扩容只能改配置，而不是继续调策略。
 *
 * @param lane           被扩容的 lane
 * @param fromWindow     扩容前窗口
 * @param toWindow       扩容后窗口
 * @param deniedInWindow 触发这次扩容的本周期「拿不到额度」次数（精确计数，不是采样）
 * @param windowMax      该 lane 的窗口硬上限（{@code window × 4}）
 */
public record ActorPermitExpansion(
        ActorLane lane,
        int fromWindow,
        int toWindow,
        long deniedInWindow,
        int windowMax
) {

    /**
     * 一行摘要。日志与落库都从这里取措辞，避免两处各写一句。
     */
    public String summary() {
        return "lane=" + lane
                + ", window=" + fromWindow + "->" + toWindow
                + ", windowMax=" + windowMax
                + ", deniedInWindow=" + deniedInWindow;
    }
}
