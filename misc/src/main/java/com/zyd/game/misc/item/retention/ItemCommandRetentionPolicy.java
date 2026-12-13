package com.zyd.game.misc.item.retention;

/**
 * <b>物品命令记录的保留策略（纯计算）</b>：把「保留多少天 + 每批多少条」换算成删除截止时刻与批量大小。
 *
 * <h2>为什么保留天数必须 >= 1</h2>
 * 命令记录是判重的唯一依据。保留期一过，旧命令会被当成新命令重新执行（重复发放）。
 * 至少要留一天，让「应答丢失后重试」这个窗口有覆盖；实际取值必须 <b>不小于允许的重试/离线恢复窗口</b>
 * （见 {@code reliable-delivery-design-2026-11-24.md} §3.3）。
 *
 * <h2>为什么按 {@code CreatedAtMs} 算</h2>
 * 受理时刻是命令的稳定属性；按它清理与「命令是什么时候做的」一一对应，
 * 不会因为某条命令被重试过很多次而延长它在表里的寿命。
 *
 * <p><b>并发</b>：不可变值对象。
 */
public final class ItemCommandRetentionPolicy {

    /** 一天的毫秒数（纯整数换算，不引入时间库：这里与时区无关）。 */
    public static final long DAY_MS = 86_400_000L;

    /** 默认每批条数：一批一次 DELETE，太多会长时间持锁、太少则往返次数过多。 */
    public static final int DEFAULT_BATCH_SIZE = 1_000;

    /** 批量上限：再大单条 SQL 的参数与锁范围都不划算，也没有实际收益。 */
    public static final int MAX_BATCH_SIZE = 10_000;

    /** 保留天数上限（1000 年）：只用来挡住「误把毫秒当天数」这类溢出。 */
    private static final long MAX_RETENTION_DAYS = 365_000L;

    private final long retentionDays;

    private final int batchSize;

    /**
     * @param retentionDays 受理后再保留多少天（&gt;= 1）
     * @param batchSize     每批处理条数（1 ~ {@link #MAX_BATCH_SIZE}）
     * @throws IllegalArgumentException 取值越界（消息里带实际值与允许范围）
     */
    public ItemCommandRetentionPolicy(long retentionDays, int batchSize) {
        if (retentionDays < 1) {
            throw new IllegalArgumentException("保留天数必须 >= 1（0 等于「立刻可清」，"
                    + "重试窗口内的命令会被当成新命令重复执行）：" + retentionDays);
        }
        if (retentionDays > MAX_RETENTION_DAYS) {
            throw new IllegalArgumentException("保留天数过大（上限 " + MAX_RETENTION_DAYS
                    + "，防止把毫秒误当天数）：" + retentionDays);
        }
        if (batchSize < 1 || batchSize > MAX_BATCH_SIZE) {
            throw new IllegalArgumentException("每批条数必须在 1~" + MAX_BATCH_SIZE + "：" + batchSize);
        }
        this.retentionDays = retentionDays;
        this.batchSize = batchSize;
    }

    /** 受理后再保留多少天。 */
    public long retentionDays() {
        return retentionDays;
    }

    /** 每批处理条数。 */
    public int batchSize() {
        return batchSize;
    }

    /**
     * 删除截止时刻：{@code CreatedAtMs <= 本值} 的行才允许删除。
     *
     * @param nowMs 当前时刻（epoch 毫秒）
     */
    public long cutoffMs(long nowMs) {
        return nowMs - Math.multiplyExact(retentionDays, DAY_MS);
    }
}
