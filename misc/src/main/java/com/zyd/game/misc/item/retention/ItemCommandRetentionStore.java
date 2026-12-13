package com.zyd.game.misc.item.retention;

import java.util.List;

/**
 * <b>物品命令记录保留清理的存储端口</b>：统计、扫描与删除都只认「受理时刻 &lt;= 截止时刻」这一条判据。
 *
 * <h2>为什么删除要分「按批」与「按命令 id 列表」两种</h2>
 * <ul>
 *   <li>不归档时用 {@link #deleteEligibleBatch}：一条 {@code DELETE ... LIMIT n} 删掉一批，
 *       不需要先把整批读出来；</li>
 *   <li>归档时用 {@link #scanEligible} + {@link #deleteEligibleByCommandIds}：必须<b>先读后删</b>，
 *       而且删的正是刚才写进归档文件的那几行。</li>
 * </ul>
 *
 * <h2>为什么所有方法都带截止时刻</h2>
 * 删除条件在 SQL 里再判一次（{@code AND CreatedAtMs <= ?}），而不是只信调用方筛选的结果：
 * 归档与删除之间隔了一次磁盘写入，这期间即使行被别处改动，
 * 「只删确实已过保留期」这条也不会被破坏。
 *
 * <p><b>并发</b>：实现必须线程安全；本工具本身是单线程 CLI，但接口不假设这一点。
 */
public interface ItemCommandRetentionStore {

    /** 一行待清理的命令记录（归档用的只读投影）。 */
    record Row(String commandId, long userId, String payloadDigest, String result, long createdAtMs) {
    }

    /**
     * 统计候选（受理时刻 &lt;= {@code cutoffMs}）。
     *
     * @param cutoffMs 删除截止时刻
     * @param userId   只统计该用户；{@code null} = 全部用户
     */
    long countEligible(long cutoffMs, Long userId);

    /**
     * 取一批候选，按 {@code CreatedAtMs, CommandId} 升序。
     *
     * <p>升序是为了让归档文件里的行顺序稳定、可复核。
     *
     * @param cutoffMs 删除截止时刻
     * @param userId   只取该用户；{@code null} = 全部用户
     * @param limit    本批最多几条（&gt; 0）
     */
    List<Row> scanEligible(long cutoffMs, Long userId, int limit);

    /**
     * 删除指定命令中<b>仍满足受理时刻条件</b>的行。
     *
     * @param cutoffMs  删除截止时刻（SQL 里再判一次，防止删掉不满足条件的行）
     * @param commandIds 刚才归档过的命令 id；空列表直接返回 0
     * @return 实际删除行数（可能小于 {@code commandIds.size()}：有行被并发删掉了）
     */
    int deleteEligibleByCommandIds(long cutoffMs, List<String> commandIds);

    /**
     * 按批删除候选（不归档时用）。
     *
     * @param cutoffMs 删除截止时刻
     * @param userId   只删该用户；{@code null} = 全部用户
     * @param limit    本批最多删几条（&gt; 0）
     * @return 实际删除行数（等于 {@code limit} 说明可能还有，调用方继续下一批）
     */
    int deleteEligibleBatch(long cutoffMs, Long userId, int limit);
}
