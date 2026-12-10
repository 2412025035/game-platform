package com.zyd.game.gameserver.zone.merge;

import java.util.Objects;

import com.zyd.game.jdbc.SqlExecutor;

/**
 * <b>排他竞争类表的合服迁移器</b>：排行榜、城池归属、竞技场名次（{@code SETTLE_AND_RESET}）。
 *
 * <h2>为什么「先结算」不是可选步骤</h2>
 * 这类数据的名次是<b>发奖依据</b>。合服后再合并，两个单元的玩家会按新规则重排 ——
 * 原本该拿第 1 名的玩家可能变成第 3 名，而奖励已经按旧名次发过了。
 * 所以顺序必须是「合服前按各自单元的名次结算发奖 → 合并时清空（或按新规则重建）」。
 * 结算动作由业务提供（{@link #SettleAndResetTableMerger(String, Runnable)}），
 * 本类只保证它<b>在清空之前</b>执行 —— 顺序写死在代码里，而不是留给调用方自觉。
 *
 * <h2>为什么是「清空目标」而不是「清空源」</h2>
 * 源库在合服完成后整库删除，源侧的数据自然消失；目标库要保留的是合服后的新周期状态，
 * 旧周期的名次留着会变成「上赛季的第 1 名还挂在榜上」。所以删的是目标单元的行。
 *
 * <p><b>并发</b>：不可变（结算动作由调用方提供，应自身幂等/线程安全）。
 */
public final class SettleAndResetTableMerger implements ZoneTableMerger {

    private final String zoneIdColumn;

    private final Runnable settlement;

    /**
     * @param zoneIdColumn 单元 id 列名
     * @param settlement   合服前的结算动作（发奖、写日志）；必须快速且幂等，抛异常即中止合服
     */
    public SettleAndResetTableMerger(String zoneIdColumn, Runnable settlement) {
        this.zoneIdColumn = ZoneMergeSqls.identifier(zoneIdColumn, "SettleAndResetTableMerger");
        this.settlement = Objects.requireNonNull(settlement, "settlement 不能为 null（先结算再清空是硬顺序）");
    }

    @Override
    public TableMergeResult merge(ZoneMergeParticipant participant, SqlExecutor sourceDb,
                                  SqlExecutor targetDb, ZoneMergeContext context) {
        if (participant.policy() != ZoneMergePolicy.SETTLE_AND_RESET) {
            throw new IllegalStateException("<SettleAndResetTableMerger> 策略不是 SETTLE_AND_RESET：table="
                    + participant.tableName() + " policy=" + participant.policy().name());
        }
        // 顺序不可交换：先结算，再清空。反过来等于「清空后才发现该发的奖没发」。
        settlement.run();
        int deleted = targetDb.update("DELETE FROM " + participant.tableName()
                        + " WHERE " + zoneIdColumn + " = ?",
                Integer.valueOf(context.targetUnitId()));
        return new TableMergeResult(participant.tableName(), participant.policy(), 0L, deleted,
                "先结算后清空：删除目标单元 " + deleted + " 行，源侧不搬运");
    }
}
