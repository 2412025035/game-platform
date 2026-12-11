/**
 * <b>玩法配置的版本与内容</b>：让客户端只比版本、不必每次登录都拉全量。
 *
 * <h2>为什么需要这一层</h2>
 * 玩法配置（奖励表、掉落、活动参数……）过去只有「读进内存」这一条路：每次改配置，客户端要么
 * 每次登录都重新拉一遍，要么永远拿旧的。这里的做法是给每个配置族一个<b>由存储分配的版本号</b>：
 * 客户端只存 {@code (族, 版本)}，登录时把版本报上来，一致就不下发内容。
 * 版本与内容放在同一个库、同一次事务里提交，否则会出现「版本涨了、内容还是旧的」——
 * 那种状态下客户端认为自己是新的，<b>永远不会</b>再拉。
 *
 * <h2>为什么与 {@code misc.config} 分开</h2>
 * {@code misc.config} 管的是两张<b>只读的既有表</b>（{@code CommonConfig} / {@code PackageStateConfig}），
 * 那两张表的列由既有的迁移链维护，本工程只能读；而玩法配置是 game-platform 自己的表
 * （{@code platform_config} 库，见 {@code db/schema/11-platform_config.schema.sql}），结构由我们定。
 * 两者的「谁能改」也不同：前者是人工改库，后者必须走发布（版本号由存储分配）。
 * 混在一个包里会让「读一张我们改不了的表」和「写一张我们负责的表」看起来是同一种事。
 *
 * <h2>为什么读与写是两个接口</h2>
 * 与 {@code misc.warzone} / {@code misc.warzone.publish} 同一条取舍：游戏服的组合根只引
 * {@link com.zyd.game.misc.gameplayconfig.GameplayConfigStore}（只读），
 * 就<b>不可能</b>在编译期误用发布能力。发布是受控角色（运维 / GM / 离线批处理）的事，
 * 它要写库、要事务，而游戏服对每条 SQL 的延迟都敏感。
 *
 * <h2>依赖方向与边界</h2>
 * 只依赖 {@code com.zyd.game.data} 的 {@code Jdbc}（连接由组合根注入，本包<b>不持有连接</b>），
 * 不认识引擎、角色、传输与协议库。本包不做缓存：缓存要回答「什么时候失效」，
 * 而版本号本身就是失效判据 —— 那属于消费方（组合根）的决策。
 */
package com.zyd.game.misc.gameplayconfig;
