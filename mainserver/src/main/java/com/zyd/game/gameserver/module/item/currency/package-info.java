/**
 * <b>物品模块 · 货币</b>：货币表的定义、Catalog 与定义来源。
 *
 * <h2>本包负责什么</h2>
 * <ul>
 *   <li>{@code CurrencyConfig}：一行货币的定义（只收服务器会用到的字段）；</li>
 *   <li>{@code CurrencyCatalog}：已装载表的进程内只读快照；</li>
 *   <li>{@code CurrencyItemSource}：把一行货币翻成 {@code ItemDefine}（{@code 物品上限} → 持有上限，
 *       {@code 上下架} → 启用）。</li>
 * </ul>
 * 字段校验不在这里：它由上一级的 {@code ItemConfigTables} 在装载时统一跑（一次报全、带列名）。
 *
 * <h2>为什么这些都放在同一个包</h2>
 * 它们只服务「货币」这一种物品：定义、快照、映射。跨类型的装配（{@code JsonlItemCatalog} /
 * {@code ItemConfigTables}）在上一级 {@code module.item}，不需要在这里重复。
 * 加一种物品时照这个包复制一份（换成 {@code stuff} / {@code prop}）即可，互不影响。
 *
 * <h2>依赖方向</h2>
 * 本包依赖 {@code config.tables}（{@code TableHolder}）、{@code misc.item}（共享模型）
 * 与上一级 {@code module.item}（{@code ItemSource} 形状与表名常量）。
 * 反向只有装配层引用本包 —— 见上一级的包说明。
 *
 * <h2>边界</h2>
 * 本包不持有用户库存、不查数据库、不做热更：配置在启动期装载一次，装载失败即启动失败。
 */
package com.zyd.game.gameserver.module.item.currency;
