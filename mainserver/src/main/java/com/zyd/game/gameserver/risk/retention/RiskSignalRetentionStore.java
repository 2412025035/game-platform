package com.zyd.game.gameserver.risk.retention;

/**
 * <b>行为信号保留清理的存储端口</b>：统计与按批删除都只认「服务端时刻 &lt;= 截止时刻」一条判据。
 *
 * <h2>为什么只需要「按批删除」</h2>
 * {@code risk_signal_log} 是只追加明细，没有「已读 / 已领取」这类需要拆分的状态列，
 * 也不建议对明细做归档（量大、可重新采集，真要留证据请在删除前用 SQL 导出）。
 * 所以端口比邮件的清理端口更小：先统计给操作者看，再一批批删。
 *
 * <h2>为什么删除方法带截止时刻</h2>
 * 统计与删除之间隔着操作者的一次确认，这期间可能有新行写入。
 * 删除条件在 SQL 里再判一次（{@code AND ServerTsMs <= ?}），
 * 「只删确实已过保留期」由数据库保证，不依赖调用方的时序假设。
 *
 * <p><b>并发</b>：实现必须线程安全；工具本身是单线程 CLI，但接口不假设这一点。
 */
public interface RiskSignalRetentionStore {

    /**
     * 统计候选（{@code ServerTsMs <= cutoffMs}）。
     *
     * @param cutoffMs 删除截止时刻
     * @return 候选行数
     */
    long countEligible(long cutoffMs);

    /**
     * 删除一批候选（{@code ServerTsMs <= cutoffMs}），按主键范围尽量少持锁。
     *
     * @param cutoffMs 删除截止时刻（SQL 里再判一次）
     * @param limit    本批最多删几行（&gt; 0）
     * @return 实际删除行数（等于 {@code limit} 说明可能还有，调用方继续下一批）
     */
    int deleteEligibleBatch(long cutoffMs, int limit);
}
