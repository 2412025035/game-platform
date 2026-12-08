package com.zyd.game.actor.pool;

/**
 * 一次<b>额度扩容</b>的既成事实（不可变快照）。它同时是日志的内容与监听器的入参 ——
 * 两条出口共用一份字段，避免"日志说扩到 128、库里写的是 96"这种对不上的情况。
 * <p>
 * <b>谁会产生它</b>：{@code ModulePermitReporter} 的每次周期上报中，某模块本周期
 * {@code denied > 0} 且模块声明了 {@link ActorPermitExpansionPolicy} 时（见
 * {@code ModuleRegistry#tryExpandPermit}）。
 * <p>
 * <b>为什么带上 {@code deniedInWindow}</b>：{@code fromPermit -> toPermit} 只说"变了"，
 * 而"为什么变"必须能回看 —— 判据只有一条（见 {@code ModulePermitReporter} 的判据词典）：
 * 本周期确实有 N 次拿不到额度。没有这个数字，事后无法区分"因为被拒而扩"与"因为配置改而变"。
 * <p>
 * <b>{@code toPermit} 可能小于 {@code policy.nextPermit(fromPermit)}</b>：扩容被
 * 「该档位 {@code Σ(额度) <= 窗口}」夹住时会被夹到窗口余量。这正是要把它记录下来的原因 ——
 * 被夹住意味着"窗口已经分完"，再想扩容只能去抬窗口，而不是继续调这个模块。
 *
 * @param module         模块名
 * @param profile        该模块所属 runtime 档位
 * @param fromPermit     扩容前额度
 * @param toPermit       扩容后额度
 * @param deniedInWindow 触发这次扩容的本周期"拿不到额度"次数（精确计数，不是采样）
 * @param maxPermits     模块自己声明的额度上限（{@link ActorPermitExpansionPolicy#maxPermits()}）
 */
public record ActorPermitExpansion(
        String module,
        ActorRuntimeProfile profile,
        int fromPermit,
        int toPermit,
        long deniedInWindow,
        int maxPermits
) {

    /**
     * 一行摘要。日志与落库都从这里取措辞，避免两处各写一句。
     */
    public String summary() {
        return "module=" + module
                + ", profile=" + profile
                + ", permit=" + fromPermit + "->" + toPermit
                + ", maxPermits=" + maxPermits
                + ", deniedInWindow=" + deniedInWindow;
    }
}
