package com.zyd.game.misc.mail.retention;

/**
 * <b>邮件保留策略（纯计算）</b>：把「保留多少天 + 每批多少条」换算成删除截止时刻与批量大小。
 *
 * <h2>为什么保留期从「到期时刻」算，而不是从「发送时刻」</h2>
 * 玩家能领的最后时刻是 {@code ExpireAtMs}。若按发送时刻算保留期，一封 30 天有效期的邮件
 * 在保留 7 天时就会被删掉 —— 玩家明明还能领，邮件却没了。按到期时刻算，
 * 「保留 7 天」的含义是「过期 7 天后才删」，与有效期长短无关。
 *
 * <h2>为什么保留天数必须 >= 1</h2>
 * 允许 0 就等于「过期即删」：GM 刚发错一封、还没来得及撤回，它就可能已经被清掉了。
 * 至少留一天，让「发现发错 → 撤回」这个人工动作有窗口。
 *
 * <p><b>并发</b>：不可变值对象。
 */
public final class MailRetentionPolicy {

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
     * @param retentionDays 过期后再保留多少天（&gt;= 1）
     * @param batchSize     每批处理条数（1 ~ {@link #MAX_BATCH_SIZE}）
     * @throws IllegalArgumentException 取值越界（消息里带实际值与允许范围）
     */
    public MailRetentionPolicy(long retentionDays, int batchSize) {
        if (retentionDays < 1) {
            throw new IllegalArgumentException("保留天数必须 >= 1（0 等于「过期即删」，"
                    + "发错的邮件来不及撤回）：" + retentionDays);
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

    /** 过期后再保留多少天。 */
    public long retentionDays() {
        return retentionDays;
    }

    /** 每批处理条数。 */
    public int batchSize() {
        return batchSize;
    }

    /**
     * 删除截止时刻：{@code ExpireAtMs <= 本值} 的行才允许删除。
     *
     * @param nowMs 当前时刻（epoch 毫秒）
     */
    public long cutoffMs(long nowMs) {
        return nowMs - Math.multiplyExact(retentionDays, DAY_MS);
    }
}
