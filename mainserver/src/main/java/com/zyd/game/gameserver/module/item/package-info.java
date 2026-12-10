/**
 * <b>物品模块</b>：物品定义与配置，按物品类型分包。
 *
 * <h2>为什么按类型分包</h2>
 * 一种物品（货币、材料……）的「定义长什么样、读哪张表、怎么校验、上限怎么算」是它自己的事。
 * 把它们放在同一个 {@code config} 包里，加一种物品就要回到公共包里改一堆分支；
 * 按类型分包后，<b>加一种物品 = 加一个类型包 + 一行来源</b>。
 *
 * <h2>目录结构</h2>
 * <ul>
 *   <li>{@code module.item.currency}：货币的定义、Catalog 与定义来源；</li>
 *   <li>{@code module.item.stuff}：材料的同类内容；</li>
 *   <li><b>本包</b>：跨类型的抽象与装配 —— {@code ItemSource}（{@link JsonlItemCatalog.Source}）、
 *       {@code JsonlItemCatalog}（按类型 + id 查定义）、{@code ItemConfigTables}（向通用装载器登记表、
 *       跑字段与跨表校验）、{@code ItemIdOverlapRule}（同一类型的 id 不重叠）。</li>
 * </ul>
 *
 * <h2>依赖方向</h2>
 * 本包是装配层，认识所有类型包（它要列出「哪张表提供哪种类型」）；
 * 类型包只依赖本包的 {@link JsonlItemCatalog.Source} 形状与 {@code misc.item} 的共享模型，
 * 不依赖彼此。因此 {@code module.item} 与各类型包之间是一条<b>双向包边</b> ——
 * 这是装配层与插件层的正常形状，JPMS 只禁止模块环、不禁止包环。
 *
 * <h2>物品域的其他部分在哪</h2>
 * <ul>
 *   <li><b>共享模型</b>（{@code ItemType} / {@code ItemDefine} / {@code ItemCatalog}）在 {@code misc.item}；</li>
 *   <li><b>用户库存写侧</b>（{@code ItemStore} / {@code UserItemService}）在
 *       {@code com.zyd.game.gameserver.user.item} —— 归属于用户域的唯一执行上下文；</li>
 *   <li>本模块<b>不</b>持有可变库存、不建数据库连接、不做跨进程写入。</li>
 * </ul>
 *
 * <h2>前置条件</h2>
 * 配置必须已装载（启动链跑过 {@code ConfigTablesInitial}）。没装载时各 Catalog 的
 * {@code get} / {@code all} 会<b>抛</b>（装配错误），而不是返回空表 ——
 * 「查不到这个 id」与「配置没加载」是两回事。
 */
package com.zyd.game.gameserver.module.item;
