package com.zyd.game.gm.risk;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * <b>看板指标（纯计算）</b>：把各表的计数换算成运营真正要看的比率。
 *
 * <h2>口径（每个公式都说明分子分母）</h2>
 * <ul>
 *   <li><b>线索确认率</b>（俗称封禁命中率）=（BANNED + APPROVED）/ 已处理线索。
 *       已处理 = APPROVED + BANNED + DISMISSED；DISMISSED 就是误报。</li>
 *   <li><b>误报率</b> = DISMISSED / 已处理线索。它是确认率的补数，
 *       两个都给出是因为看板上的「误报」比「1 - 命中」更直观。</li>
 *   <li><b>申诉通过率</b> = ACCEPTED / 已处理申诉（ACCEPTED + REJECTED）。</li>
 * </ul>
 *
 * <h2>为什么分母为 0 时返回 0 而不是 NaN</h2>
 * 新部署的第一天所有分母都是 0；返回 0 让前端直接显示，返回 NaN 会让整页变成「NaN%」。
 * 调用方需要区分「没有数据」时看对应的分母计数（{@code decided}），比率本身不承担这个语义。
 *
 * <h2>为什么在这里而不是 SQL 里算</h2>
 * 比率是口径问题，口径只写一处、可单测；SQL 只负责计数。
 */
public final class RiskMetrics {

    private RiskMetrics() {
    }

    /** 线索确认率（BANNED + APPROVED 占已处理线索）。 */
    public static double confirmRate(Map<String, Long> reviewsByStatus) {
        long banned = count(reviewsByStatus, "BANNED");
        long approved = count(reviewsByStatus, "APPROVED");
        long dismissed = count(reviewsByStatus, "DISMISSED");
        long decided = banned + approved + dismissed;
        return decided == 0 ? 0.0 : round((double) (banned + approved) / decided);
    }

    /** 误报率（DISMISSED 占已处理线索）。 */
    public static double falsePositiveRate(Map<String, Long> reviewsByStatus) {
        long dismissed = count(reviewsByStatus, "DISMISSED");
        long decided = count(reviewsByStatus, "BANNED") + count(reviewsByStatus, "APPROVED") + dismissed;
        return decided == 0 ? 0.0 : round((double) dismissed / decided);
    }

    /** 申诉通过率（ACCEPTED 占已处理申诉）。 */
    public static double appealAcceptRate(Map<String, Long> appealsByStatus) {
        long accepted = count(appealsByStatus, "ACCEPTED");
        long rejected = count(appealsByStatus, "REJECTED");
        long decided = accepted + rejected;
        return decided == 0 ? 0.0 : round((double) accepted / decided);
    }

    /**
     * 占比（分布图用）：每个值除以总和。
     *
     * @return 保持原有顺序；总和为 0 时全部为 0
     */
    public static Map<String, Double> shares(Map<String, Long> counts) {
        Map<String, Double> out = new LinkedHashMap<>();
        long total = counts == null ? 0 : counts.values().stream().mapToLong(Long::longValue).sum();
        if (counts != null) {
            for (Map.Entry<String, Long> entry : counts.entrySet()) {
                out.put(entry.getKey(), total == 0 ? 0.0 : round((double) entry.getValue() / total));
            }
        }
        return out;
    }

    private static long count(Map<String, Long> map, String key) {
        return map == null ? 0 : map.getOrDefault(key, 0L);
    }

    /** 保留四位小数：比率只用于展示与对比，多余的精度没有意义。 */
    private static double round(double value) {
        return Math.round(value * 10_000d) / 10_000d;
    }
}
