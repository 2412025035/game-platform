/**
 * <b>离线 DDL 批处理</b>：对分片库（玩家库 / 单元库）与单库（资源库 / {@code platform_*}）按序执行幂等 DDL。
 *
 * <h2>为什么需要它</h2>
 * 玩家资产库是「1 原始服 = 1 独立库」（{@code user_z<zoneId>}），服共有资产是
 * 「1 合服单元 = 1 独立库」（{@code zone_u<unitId>}）。这些库会随开服 / 合服不断增加，
 * 而且可能分布在不同的云 MySQL 实例上。给它们加列 / 建表只能逐个库执行，
 * 手工做既容易漏，也无法回答「哪些库已经跑过、哪些没跑」。
 *
 * <p><b>单库为什么也在同一个工具里</b>：{@code resource} / {@code platform_config} /
 * {@code platform_item} / … 每个只有一份，看起来「手工跑一条就完了」。但脚本的组织方式
 * （{@code game-platform/db/schema/*.sql} 按文件名顺序、必须幂等）与分片库完全相同，
 * 而且同样要回答「这份脚本跑过没有」。合并成一个 {@code --scope} 后，
 * 命令、报告格式、幂等约束都只有一套（见 {@link com.zyd.game.gameserver.ops.ddl.DdlScope}）。
 *
 * <h2>几条硬约束（改之前必读）</h2>
 * <ul>
 *   <li><b>只执行幂等 DDL</b>：脚本必须可以重复执行（{@code CREATE TABLE IF NOT EXISTS} /
 *       先查 {@code information_schema} 再 {@code PREPARE}）。工具<b>不提供</b>事务回滚 ——
 *       MySQL 的 DDL 是隐式提交的，声称「失败就回滚」只会骗人；</li>
 *   <li><b>不依赖 {@code SUPER} / {@code CREATE ROUTINE}</b>：幂等判断走
 *       {@code information_schema.COLUMNS} + {@code PREPARE/EXECUTE}，不建存储过程；</li>
 *   <li><b>口令只从仓库外的 properties 读</b>：命令行参数里只有路径，日志与报告里只有
 *       {@code host:port}（见 {@link com.zyd.game.gameserver.ops.ddl.DdlInstance}）；</li>
 *   <li><b>单库失败即停</b>：报告里写清「已成功 / 失败库 + 原始错误 / 剩余未执行」。
 *       因为脚本幂等，修好之后<b>整批重跑</b>即可（已成功的库再跑一遍是空操作）。</li>
 * </ul>
 *
 * <h2>库清单从哪来</h2>
 * <ul>
 *   <li><b>分片库</b>：资源库的 {@code LogicDbSource} / {@code PhysicalDbSource}（经
 *       {@code ResourceDbConfigLoader}）+ 实例上的 {@code SHOW DATABASES}。
 *       也就是说：<b>只对服务端真正登记过的库执行</b> —— 未登记的库服务端本来也用不了，
 *       给它建表没有意义，反而会让「哪些库该存在」多出第二个答案；</li>
 *   <li><b>单库</b>：库名由 {@link com.zyd.game.gameserver.ops.ddl.DdlScope} 固定给出，
 *       实例来自 {@code --credentials}。不扫实例 —— 库不存在时执行期 {@code setCatalog}
 *       会明确失败，而不是变成一个「空计划」。</li>
 * </ul>
 *
 * <p><b>并发</b>：全部类型无共享可变状态；本包是离线 CLI 的组成部分，不在游戏服主链上。
 */
package com.zyd.game.gameserver.ops.ddl;
