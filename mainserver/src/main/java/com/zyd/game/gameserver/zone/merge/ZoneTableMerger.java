package com.zyd.game.gameserver.zone.merge;

import com.zyd.game.jdbc.SqlExecutor;

/**
 * <b>「一张表怎么从源库搬到目标库」</b>：合服迁移器的唯一扩展点。
 *
 * <h2>为什么签名里有两个独立的 {@link SqlExecutor}</h2>
 * 源与目标是<b>两个独立的物理实例</b>（不同 RDS 实例、不同账号、彼此不可见）。
 * 所以这里<b>严禁</b>拼跨库 SQL（{@code INSERT INTO a.t SELECT * FROM b.t}）：
 * 那条语句要么语法失败，要么在「两个实例恰好在同一台服务器上」的开发环境里成功，
 * 上线后才失败 —— 是最典型的「测试环境跑通、生产炸」。
 * 实现必须在 Java 侧：从 {@code sourceDb} 分批 {@code SELECT} → 按策略转换 → 批量写 {@code targetDb}。
 *
 * <h2>为什么把参与方也传进来</h2>
 * 表名与策略来自 {@link ZoneMergeParticipant}（登记在 {@link ZoneMergeRegistry} 里），
 * 同一个迁移器实现要服务多张表（例如 {@link KvCounterTableMerger} 服务所有键值表）。
 * 把参与方当参数传，比「一个表一个迁移器实例」少一层装配，也让报表能直接打印业务说明。
 *
 * <p><b>失败语义</b>：抛异常即中止整次合服 —— 调用方不得「跳过失败的表继续合」，
 * 那等于把没搬完的源库删掉。合服器不提供「部分成功」的返回。
 *
 * <p><b>并发</b>：实现应无状态或只读；同一实例可能被多张表复用。
 */
public interface ZoneTableMerger {

    /**
     * 把 {@code participant.tableName()} 这张表从源库搬到目标库。
     *
     * @param participant 表名 + 策略 + 业务说明（来自注册表）
     * @param sourceDb    源单元的库（{@code zone_u<from>}）
     * @param targetDb    目标单元的库（{@code zone_u<to>}）
     * @param context     源/目标单元 id 与批大小
     * @return 本表的搬运统计（读了多少行、写了多少行、给运维看的一句话）
     * @throws IllegalStateException 策略与迁移器不匹配、表结构缺列、或 SQL 失败
     */
    TableMergeResult merge(ZoneMergeParticipant participant, SqlExecutor sourceDb, SqlExecutor targetDb,
                           ZoneMergeContext context);
}
