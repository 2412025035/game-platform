package com.zyd.game.gameserver.zone.merge;

/**
 * <b>一次合服搬运的参数</b>：源单元、目标单元与每批行数。
 *
 * <h2>为什么源/目标单元 id 是必填而不是可推导</h2>
 * 合服器拿到的两个 {@code SqlExecutor} 只知道自己连的是哪个库，<b>不知道</b>自己扮演源还是目标 ——
 * 让迁移器去猜（比如「表里最大的 ZoneId 就是目标」）会在空库上直接猜错，
 * 而猜错的方向是「把目标的数据写回源」，源库随后被删 —— 数据永久丢失。
 * 所以方向由调用方显式给出，迁移器只按 {@code sourceUnitId}/{@code targetUnitId} 行事。
 *
 * <h2>为什么禁止「自己合自己」</h2>
 * {@code source == target} 时 {@code MERGE_KV_SUM} 会把每个计数翻倍，且没有任何报错。
 * 这是配置写错（把单元 id 填了两遍）最容易出现的形态，所以在构造期就拒绝。
 *
 * <p><b>并发</b>：不可变。
 */
public final class ZoneMergeContext {

    /** 默认每批行数：500 行一批，单批参数个数可控，又能让 10 万行的表只需 200 次往返。 */
    public static final int DEFAULT_BATCH_SIZE = 500;

    private final int sourceUnitId;

    private final int targetUnitId;

    private final int batchSize;

    /** 使用 {@link #DEFAULT_BATCH_SIZE}。 */
    public ZoneMergeContext(int sourceUnitId, int targetUnitId) {
        this(sourceUnitId, targetUnitId, DEFAULT_BATCH_SIZE);
    }

    /**
     * @param sourceUnitId 源合服单元 id（被合掉的那个，> 0）
     * @param targetUnitId 目标合服单元 id（保留的那个，> 0，且不能等于源）
     * @param batchSize    每批行数（>= 1）
     */
    public ZoneMergeContext(int sourceUnitId, int targetUnitId, int batchSize) {
        if (sourceUnitId <= 0) {
            throw new IllegalArgumentException("<ZoneMergeContext> sourceUnitId 必须为正：" + sourceUnitId);
        }
        if (targetUnitId <= 0) {
            throw new IllegalArgumentException("<ZoneMergeContext> targetUnitId 必须为正：" + targetUnitId);
        }
        if (sourceUnitId == targetUnitId) {
            throw new IllegalArgumentException("<ZoneMergeContext> 源与目标不能是同一个单元：unitId="
                    + sourceUnitId + "（自己合自己会把累计计数翻倍，且不会报错）");
        }
        if (batchSize < 1) {
            throw new IllegalArgumentException("<ZoneMergeContext> batchSize 必须 >= 1：" + batchSize);
        }
        this.sourceUnitId = sourceUnitId;
        this.targetUnitId = targetUnitId;
        this.batchSize = batchSize;
    }

    public int sourceUnitId() {
        return sourceUnitId;
    }

    public int targetUnitId() {
        return targetUnitId;
    }

    public int batchSize() {
        return batchSize;
    }

    @Override
    public String toString() {
        return "ZoneMergeContext[source=" + sourceUnitId + " target=" + targetUnitId
                + " batch=" + batchSize + ']';
    }
}
