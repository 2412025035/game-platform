package com.zyd.game.misc.warzone.publish;

/**
 * 生效区间的<b>衔接规则</b>：新版本开始时，上一版本必须在那一刻结束。
 *
 * <p><b>为什么要有这个类</b>：任务书 §8.4 要求「同一用途、同一时刻只能选出一个版本，
 * 生效区间不能有含糊重叠」。这条规则如果不写在一处，每个存储适配器都会自己实现一遍 ——
 * 于是文件仓储按「新版本覆盖旧版本」、数据库仓储按「谁先写谁生效」，而两者都自称符合契约。
 * 衔接规则是<b>领域规则</b>，不是存储细节，所以它在这里，由实现调用。
 *
 * <p><b>为什么不允许「新版本开始得比上一版本还早」</b>：那等于在已生效的历史里插入一段新安排，
 * 已经按旧版本跑过一段的活动会与新版本重叠。要改历史只能发布新版本（回滚也是发布新版本），
 * 不能靠把时间倒回去。
 *
 * <p><b>并发</b>：无状态，纯函数。
 */
public final class EffectiveWindows {

    private EffectiveWindows() {
    }

    /**
     * 计算「被新版本取代的上一版本」应结束在什么时刻。
     *
     * @param previousFromMs 上一版本的生效起点（必须已有上一版本才调用）
     * @param newFromMs      新版本的生效起点
     * @return 上一版本的新终点（= {@code newFromMs}，左闭右开语义下与新版本不重叠）
     * @throws IllegalArgumentException {@code newFromMs <= previousFromMs}：
     *         既包括「倒填历史」，也包括「同一时刻发布两个版本」——
     *         后者会让 {@code snapshotFor} 在该时刻有两个答案
     */
    public static long replacedEnd(long previousFromMs, long newFromMs) {
        if (newFromMs <= previousFromMs) {
            throw new IllegalArgumentException("新版本生效起点必须晚于上一版本：上一版本 from=" + previousFromMs
                    + "，新版本 from=" + newFromMs
                    + "（同一时刻或更早会让 snapshotFor 在该时刻有两个答案，或改动已生效的历史）");
        }
        return newFromMs;
    }
}
