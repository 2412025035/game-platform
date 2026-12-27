package com.zyd.game.misc.writebehind;

import java.util.function.LongPredicate;

/**
 * <b>支持按合服单元过滤的刷库目标</b>（M1 按单元排空用）。
 *
 * <p>默认的 {@link FlushTarget#flush()} 是全局刷；切主排空只应刷目标单元的待落库内容，
 * 否则会为其他单元的在线玩家触发全服刷库。实现按 {@code belongsToUnit}（用户 id → 是否属于该单元）
 * 过滤自己的待落库条目；不支持过滤的模块由调用方回退到一次全局 {@code flush()}。
 */
public interface UnitFlushTarget extends FlushTarget {

    /**
     * 只刷属于指定单元的内容。
     *
     * @param unitId        目标合服单元
     * @param belongsToUnit 用户 id 是否属于该单元（由数据面拓扑给出）
     * @return 本次写掉的条目数
     * @throws RuntimeException 没刷成功（未写条目必须保留，下一轮重试）
     */
    FlushOutcome flushUnit(int unitId, LongPredicate belongsToUnit);
}
