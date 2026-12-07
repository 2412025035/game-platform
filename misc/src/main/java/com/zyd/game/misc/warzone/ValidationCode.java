package com.zyd.game.misc.warzone;

/**
 * 战区校验的失败码。每一种都<b>必须能指名到 zone 或组</b> ——
 * 只说「校验失败」的报错，等于让人手工比对整份划分。
 */
public enum ValidationCode {

    /** 目录里没有这个 zoneId。 */
    UNKNOWN_ZONE,

    /** 同一个 zone 出现在两个组。 */
    DUPLICATE_ASSIGNMENT,

    /** 符合条件（或显式列出）的 zone 没有被分配。 */
    MISSING_ZONE,

    /** 同一合服单元（resourceId）的 zone 被分到不同战区。 */
    MERGE_UNIT_SPLIT,

    /** 一个组里混了不同隔离域。 */
    ISOLATION_VIOLATION,

    /** 组大小不等于配置（末组按 {@link RemainderPolicy} 处置）。 */
    GROUP_SIZE_MISMATCH,

    /** 空组。 */
    EMPTY_GROUP,

    /** {@code basisMs} 不在允许窗口（例如早于目录版本生成时间）。 */
    BASIS_TIME_INVALID,

    /**
     * 区间策略里两个 {@link ZoneIdRange} 有交集。
     *
     * <p>为什么拒绝而不是「取第一个命中的区间」：重叠时同一组区服会同时属于两个逻辑战区，
     * 最终落到哪个组取决于遍历顺序 —— 两个进程可能给出两种答案，而两边都自称符合规则。
     */
    OVERLAPPING_RANGE
}