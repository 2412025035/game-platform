/**
 * <b>合服时「服共有资产」怎么搬</b>：策略枚举、参与方契约与注册表。
 *
 * <p><b>为什么要有这一层</b>：合服不迁移玩家表（玩家永远落 {@code user_z<originZoneId>}），
 * 但服共有资产（公会、排行榜、世界 Boss、拍卖行、全服计数器）确实要从
 * 源 {@code zone_u<from>} 迁并进目标 {@code zone_u<to>}。每张表的合并规则都不一样，
 * 而<b>漏掉一张表的后果是「数据静默消失」</b> —— 所以规则必须显式登记，
 * 并在合服前用 {@code ZoneMergeRegistry#validateAgainstTables} 对库里的真实表名做一次对账。
 *
 * <p><b>四类策略</b>（见 {@link com.zyd.game.gameserver.zone.merge.ZoneMergePolicy}）：
 * 独立实体原样拷入、带唯一名冲突改名、单服键值按规则聚合、排他竞争类先结算再清空、
 * 永久荣誉保留原区号。
 *
 * <p><b>依赖方向</b>：本包依赖 {@code com.zyd.game.jdbc}（迁移器只认 {@code SqlExecutor}），
 * <b>不依赖</b> {@code db.runtime} 与 {@code zone.storage} —— 源/目标两个执行器由调用方传进来，
 * 所以同一个迁移器既能跑两个独立 MySQL 实例，也能跑内存假库。
 * 具体怎么搬见 {@link com.zyd.game.gameserver.zone.merge.ZoneMergeExecutor}：
 * 键值表用 {@link com.zyd.game.gameserver.zone.merge.KvCounterTableMerger}，
 * 独立实体用 {@link com.zyd.game.gameserver.zone.merge.CopyTableMerger}，
 * 排他竞争类用 {@link com.zyd.game.gameserver.zone.merge.SettleAndResetTableMerger}。
 *
 * <p><b>并发</b>：注册表在启动期登记、运行期 {@code seal()}；登记与封印互斥，
 * 封印后的读无锁。
 */
package com.zyd.game.gameserver.zone.merge;
