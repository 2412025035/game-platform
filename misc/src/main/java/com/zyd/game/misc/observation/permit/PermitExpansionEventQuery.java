package com.zyd.game.misc.observation.permit;

/**
 * 扩容记录的只读查询参数（已规范化）。GM 与排障脚本共用。
 *
 * <p><b>为什么每条参数都要有边界</b>：这是唯一能读到整张 {@code actor_permit_expansion_log} 的地方，
 * 而表只增不改、按时间归档。不设边界的查询等于「一次点开页面把库读瘫」。
 * 规范化规则全部在 {@link #of} 里做完，调用方不再二次判断：
 * <ul>
 *   <li>{@code limit} 夹到 {@code [1, }{@value #MAX_LIMIT}{@code ]}，默认 {@value #DEFAULT_LIMIT}；</li>
 *   <li>{@code offset} 小于 0 按 0（负数在 SQL 里是语法错误，不值得为此报 500）；</li>
 *   <li>不给时间范围 → 默认最近 {@value #DEFAULT_RANGE_HOURS} 小时；</li>
 *   <li>时间跨度超过 {@value #MAX_RANGE_DAYS} 天 → 拒绝（不是静默截断：截断会让人
 *       「查了很久也没看到那条」，而原因不在数据里）。</li>
 * </ul>
 *
 * @param module 模块名过滤；{@code null} 表示不过滤
 * @param fromMs 起始时刻（含）
 * @param toMs   结束时刻（含）
 * @param limit  本页最多返回多少行
 * @param offset 跳过多少行
 */
public record PermitExpansionEventQuery(
        String module,
        long fromMs,
        long toMs,
        int limit,
        int offset) {

    /** 默认每页大小。 */
    public static final int DEFAULT_LIMIT = 50;

    /** 每页上限。超过它说明需要的是导出，而不是翻页。 */
    public static final int MAX_LIMIT = 200;

    /** 默认时间窗口（小时）。扩容本身很少，24 小时足够看到「今天扩过什么」。 */
    public static final int DEFAULT_RANGE_HOURS = 24;

    /** 允许一次查询的最长时间跨度（天）。 */
    public static final int MAX_RANGE_DAYS = 31;

    /**
     * 规范化并校验参数。
     *
     * @param module 模块名过滤；空白表示不过滤
     * @param fromMs 起始时刻；{@code <= 0} 表示「未给」
     * @param toMs   结束时刻；{@code <= 0} 表示「未给」
     * @param limit  {@code <= 0} 表示用默认值
     * @param offset 负数按 0
     * @return 已规范化的查询
     * @throws IllegalArgumentException 时间跨度超限，或结束早于开始
     */
    public static PermitExpansionEventQuery of(String module, long fromMs, long toMs, int limit, int offset) {
        long effectiveTo = toMs > 0 ? toMs : System.currentTimeMillis();
        long effectiveFrom = fromMs > 0 ? fromMs : effectiveTo - DEFAULT_RANGE_HOURS * 3_600_000L;
        if (effectiveFrom > effectiveTo) {
            throw new IllegalArgumentException(
                    "fromMs 不能晚于 toMs：from=" + effectiveFrom + " to=" + effectiveTo);
        }
        long maxSpan = MAX_RANGE_DAYS * 86_400_000L;
        if (effectiveTo - effectiveFrom > maxSpan) {
            throw new IllegalArgumentException(
                    "时间跨度超过 " + MAX_RANGE_DAYS + " 天（" + (effectiveTo - effectiveFrom) + " ms）；"
                            + "请缩小范围或分批查");
        }
        int effectiveLimit = limit <= 0 ? DEFAULT_LIMIT : Math.min(limit, MAX_LIMIT);
        int effectiveOffset = Math.max(offset, 0);
        String effectiveModule = (module == null || module.isBlank()) ? null : module.trim();
        return new PermitExpansionEventQuery(effectiveModule, effectiveFrom, effectiveTo,
                effectiveLimit, effectiveOffset);
    }

    /**
     * 实际执行时取的行数：多取一行用来判断「还有下一页」，避免再跑一次 {@code COUNT}。
     */
    public int fetchLimit() {
        return limit + 1;
    }
}
