/**
 * <b>物品模块 · 材料</b>：材料表的定义、Catalog 与定义来源。
 *
 * <h2>本包负责什么</h2>
 * <ul>
 *   <li>{@code StuffConfig}：一行材料的定义（只收服务器会用到的字段）；</li>
 *   <li>{@code StuffCatalog}：已装载表的进程内只读快照；</li>
 *   <li>{@code StuffItemSource}：把一行材料翻成 {@code ItemDefine}（材料没有「持有上限」列，
 *       按不限处理；{@code 上下架} → 启用）。</li>
 * </ul>
 * 字段校验不在这里：它由上一级的 {@code ItemConfigTables} 在装载时统一跑。
 *
 * <h2>为什么这些都放在同一个包</h2>
 * 与 {@code module.item.currency} 同一条：它们只服务「材料」这一种物品，跨类型装配在上一级。
 *
 * <h2>依赖方向</h2>
 * 本包依赖 {@code config.tables}、{@code misc.item} 与上一级 {@code module.item}
 * （{@code ItemSource} 形状与表名常量）。反向只有装配层引用本包。
 *
 * <h2>边界</h2>
 * 本包不持有用户库存、不查数据库、不做热更；配置在启动期装载一次，装载失败即启动失败。
 */
package com.zyd.game.gameserver.module.item.stuff;
