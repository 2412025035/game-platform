package com.zyd.game.gameserver.risk.retention;

/**
 * <b>行为信号保留策略（纯计算）</b>：把「保留多少天 + 每批多少条」换算成删除截止时刻与批量大小。
 *
 * <h2>为什么保留天数必须 &gt;= 1</h2>
 * 明细是脚本识别的证据来源：允许 0 就等于「当天即删」，一次误配置就会把正在排查的数据清掉。
 * 至少留一天，让「发现删错配置 → 改回 → 重跑」这个人工动作有窗口。
 *
 * <h2>为什么有上限</h2>
 * 保留过久会让表无限增长（每个玩家每条指令一行）；上限同时挡住「误把毫秒当天数」的溢出。
 *
 * <p><b>并发</b>：不可变值对象。
 */
public final class RiskSignalRetentionPolicy {

    /** 一天的毫秒数（纯整数换算，与时区无关）。 */
    public static final long DAY_MS = 86_400_000L;

    /** 默认保留天数：足以覆盖「一个赛季的排查窗口」。 */
    public static final long DEFAULT_RETENTION_DAYS = 30L;

    /** 默认每批条数：一批一次 DELETE，太多会长时间持锁、太少则往返次数过多。 */
    public static final int DEFAULT_BATCH_SIZE = 2_000;

    /** 批量上限：再大单条 SQL 的参数与锁范围都不划算。 */
    public static final int MAX_BATCH_SIZE = 10_000;

    /** 保留天数上限（1000 年）：只用来挡住「误把毫秒当天数」这类溢出。 */
    private static final long MAX_RETENTION_DAYS = 365_000L;

    private final long retentionDays;

    private final int batchSize;

    /**
     * @param retentionDays 保留多少天（&gt;= 1）
     * @param batchSize     每批处理条数（1 ~ {@link #MAX_BATCH_SIZE}）
     * @throws IllegalArgumentException 取值越界（消息里带实际值与允许范围）
     */
    public RiskSignalRetentionPolicy(long retentionDays, int batchSize) {
        if (retentionDays < 1) {
            throw new IllegalArgumentException("保留天数必须 >= 1（0 等于「当天即删」，"
                    + "会把正在排查的明细清掉）：" + retentionDays);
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

    /** 保留多少天。 */
    public long retentionDays() {
        return retentionDays;
    }

    /** 每批处理条数。 */
    public int batchSize() {
        return batchSize;
    }

    /**
     * 删除截止时刻：{@code ServerTsMs <= 本值} 的行才允许删除。
     *
     * @param nowMs 当前时刻（epoch 毫秒）
     */
    public long cutoffMs(long nowMs) {
        return nowMs - Math.multiplyExact(retentionDays, DAY_MS);
    }
}
