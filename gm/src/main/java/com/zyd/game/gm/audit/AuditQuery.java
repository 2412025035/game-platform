package com.zyd.game.gm.audit;

/**
 * 审计查询的参数（已规范化）。
 *
 * <p><b>为什么每条参数都要有边界</b>：这是唯一能读到整张审计表的地方，
 * 而表只增不改、没有分区。不设边界的查询就是「一次点开页面把库读瘫」的入口 ——
 * 表现是管理员自己把 GM 拖慢，而日志里看不出是谁造成的（那次请求也会被审计，
 * 但它已经被卡在查询里了）。
 *
 * <p>规范化规则（都在 {@link #of} 里做完，控制器不再二次判断）：
 *
 * <ul>
 * <li>{@code limit} 夹到 {@code [1, }{@value #MAX_LIMIT}{@code ]}，默认 {@value #DEFAULT_LIMIT}；</li>
 * <li>{@code offset} 小于 0 按 0 处理（负数在 SQL 里是语法错误，不值得为此报 500）；</li>
 * <li>不给时间范围 → 默认最近 {@value #DEFAULT_RANGE_HOURS} 小时；</li>
 * <li>时间范围超过 {@value #MAX_RANGE_DAYS} 天 → 拒绝（不是静默截断：静默截断会让人
 * 「查了很久还是没看到那条」，而原因不在数据里）。</li>
 * </ul>
 *
 * @param operator 操作员过滤；{@code null} 表示不过滤
 * @param outcome  结论过滤；{@code null} 表示不过滤
 * @param fromMs   起始时刻（含）
 * @param toMs     结束时刻（含）
 * @param limit    本页最多返回多少行
 * @param offset   跳过多少行
 */
public record AuditQuery(
        String operator,
        AuditOutcome outcome,
        long fromMs,
        long toMs,
        int limit,
        int offset) {

    /** 默认每页大小：够一次人工扫读，又不至于让响应过大。 */
    public static final int DEFAULT_LIMIT = 50;

    /** 每页上限。超过它说明需要的是导出，而不是翻页 —— 导出要单独设计（限速、落盘、审批）。 */
    public static final int MAX_LIMIT = 200;

    /** 默认时间窗口（小时）。 */
    public static final int DEFAULT_RANGE_HOURS = 24;

    /** 允许一次查询的最长时间跨度（天）。 */
    public static final int MAX_RANGE_DAYS = 31;

    /**
     * 规范化并校验参数。
     *
     * @param operator 操作员过滤，可为空白（不过滤）
     * @param outcome  结论过滤，可为 {@code null}
     * @param fromMs   起始时刻；{@code <= 0} 表示「未给」
     * @param toMs     结束时刻；{@code <= 0} 表示「未给」
     * @param limit    {@code <= 0} 表示用默认值
     * @param offset   负数按 0
     * @return 已规范化的查询
     * @throws IllegalArgumentException 时间跨度超过 {@value #MAX_RANGE_DAYS} 天，或结束早于开始
     */
    public static AuditQuery of(String operator, AuditOutcome outcome,
                                long fromMs, long toMs, int limit, int offset) {
        long effectiveTo = toMs > 0 ? toMs : System.currentTimeMillis();
        long effectiveFrom = fromMs > 0
                ? fromMs
                : effectiveTo - DEFAULT_RANGE_HOURS * 3_600_000L;
        if (effectiveFrom > effectiveTo) {
            throw new IllegalArgumentException("fromMs 不能晚于 toMs：from=" + effectiveFrom + " to=" + effectiveTo);
        }
        long maxSpan = MAX_RANGE_DAYS * 86_400_000L;
        if (effectiveTo - effectiveFrom > maxSpan) {
            // 不静默截断：截断后「查不到那条记录」会被当成「记录没写进去」。
            throw new IllegalArgumentException(
                    "时间跨度超过 " + MAX_RANGE_DAYS + " 天（" + (effectiveTo - effectiveFrom) + " ms）；"
                            + "请缩小范围或分批查");
        }
        int effectiveLimit = limit <= 0 ? DEFAULT_LIMIT : Math.min(limit, MAX_LIMIT);
        int effectiveOffset = Math.max(offset, 0);
        String effectiveOperator = (operator == null || operator.isBlank()) ? null : operator.trim();
        return new AuditQuery(effectiveOperator, outcome, effectiveFrom, effectiveTo,
                effectiveLimit, effectiveOffset);
    }

    /** 实际执行时取的行数：多取一行用来判断「还有下一页」，避免再跑一次 COUNT。 */
    int fetchLimit() {
        return limit + 1;
    }
}
