/**
 * <b>玩家资产的分片路由</b>：把「用户 id」映射到「目标标识」，再把目标标识映射到该目标的数据层。
 *
 * <p><b>为什么统一在这里</b>：物品、流水、命令记录、邮件四张表的分片键都是 {@code userId}，
 * 而「目标怎么算」必须<b>四张表共用同一个判断</b> —— 各写一遍的结果是「读 A 库、写 B 库」，
 * 那种错误在两边日志里都看不出来（余额像凭空变化）。
 *
 * <p><b>实现家族</b>：
 * <ul>
 *   <li>{@link com.zyd.game.gameserver.db.shard.ZoneUserShardRouter}：<b>新模型的生产主力</b>。
 *       玩家 id 的十进制区号前缀 → {@code UserDbRouteTable} → {@code user_z<originZoneId>}；</li>
 *   <li>{@link com.zyd.game.gameserver.db.shard.DbGroupShardRouter}：仍由工作区库组选库的表
 *       （account / config / warzone）。{@code ItemStoreConfig} 的 {@code dbGroup} 模式
 *       已于 2026-12-04 退出（配了启动期失败），玩家资产统一走 {@code UserDbRouteTable}；</li>
 *   <li>{@link com.zyd.game.gameserver.db.shard.SingleUserShardRouter}：单库单表
 *       （本地开发 / 单库用例）；</li>
 *   <li>{@link com.zyd.game.gameserver.db.shard.FunctionUserShardRouter}：用两个函数表达的自定义路由。</li>
 * </ul>
 *
 * <p><b>模块不要各写一个分片适配器</b>：{@link com.zyd.game.gameserver.db.shard.ShardedStore}
 * 统一了「目标 → 类型化仓储」的缓存与失败语义，模块只提供
 * 「目标标识 + 执行器 → 仓储」的工厂。缓存单位是目标（区），不是用户；
 * 目标标识里混进 userId 时会在 4096 个目标处告警（见 {@code ShardedStore}）。
 *
 * <p><b>按玩家 vs 按区服</b>：{@link com.zyd.game.gameserver.db.shard.ShardRouter} 是两者的
 * 公共面（分片键统一成 {@code long}）；{@link com.zyd.game.gameserver.db.shard.UserShardRouter}
 * 是玩家 id，{@code zone.storage.ZoneShardRouter} 是区服 id。
 * 老库组（account / config / warzone / 单库）用
 * {@link com.zyd.game.gameserver.db.shard.DbGroupShardRouter} 接到同一套 {@code ShardedStore}。
 *
 * <p><b>全量扫描</b>：玩家侧用 {@link com.zyd.game.gameserver.db.shard.UserShardCatalog}
 * 的 {@code targetIdsOfUnit} / {@code allTargetIds}，它与单用户路由同源；
 * <b>不要</b>再用 {@code DbGroup#getDbs()} 推导玩家分片（那是第二套说法）。
 *
 * <p><b>装配</b>：{@link com.zyd.game.gameserver.db.shard.ShardRouters} 是唯一装配点
 * （路由表来源 + {@code DbManager::asSqlExecutor} + 表名），调用点只给表名。
 *
 * <p><b>一条 SQL 落到哪</b>：{@link com.zyd.game.gameserver.db.shard.ShardedStore} 交给仓储的
 * 执行器由 {@link com.zyd.game.gameserver.db.shard.TargetedSqlExecutor} 包了一层 ——
 * 独立 logger {@code com.zyd.game.gameserver.db.shard.SqlRoute} 上，DEBUG 形如
 * {@code <shard user_z7.user_item> query SELECT ...}，失败时 WARN 同一条目标 + SQL 并原样抛出。
 * 代码里要主动问时用 {@code targetOf(long)} / {@code handleOf(long)}
 * （{@link com.zyd.game.gameserver.db.shard.ShardHandle}）。
 *
 * <p><b>依赖方向</b>：本包依赖 {@code db.config} / {@code db.runtime} / {@code zone.config}，
 * 被 {@code user.item} 与 {@code user.mail} 依赖。不反向依赖任何业务包。
 *
 * <p><b>并发</b>：所有实现都必须线程安全 —— 路由在用户上下文与刷库线程上并发调用。
 */
package com.zyd.game.gameserver.db.shard;
