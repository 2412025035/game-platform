/**
 * <b>物品的共享模型</b>：类型、定义、数量、结果码，以及定义文件的解析。
 *
 * <h2>这里有什么、没有什么</h2>
 * <ul>
 *   <li>有：{@code Item}（类型 + 定义 id + 数量）、{@code ItemType}、{@code ItemDefine}、
 *       {@code ItemCatalog} 及文件加载、{@code ItemHolding}（只读持有量）、
 *       {@code ItemResult}（业务结果码）、{@code ItemChangeReason}（变更原因）；</li>
 *   <li><b>没有</b>：用户库存的仓储（{@code ItemStore}）、写服务、{@code ItemChangeContext}
 *       —— 它们在 {@code com.zyd.game.gameserver.user.item}，只有拥有该用户的那台游戏服能装配。</li>
 * </ul>
 *
 * <h2>为什么这么分</h2>
 * 「物品是什么」是所有角色都要知道的事实：GM 要展示定义与持有、跨服要结算、游戏服要发放。
 * 但「谁能改某个人的库存」不是共享能力 —— 两个进程各自持有一个仓储实现，就能各自通过上限校验
 * 再一起把数量写超，而两边日志都显示成功。所以本包只放不可变描述与纯计算，
 * 状态写入留在状态所有者那里。
 *
 * <h2>物品的粒度</h2>
 * 只承载「同一 id + 一个数量」能描述完的东西（货币、道具）。武将、装备实例这类
 * 每件都有独立属性的事物有自己的领域模型，不进这里 —— 混进来会让「数量」失去意义。
 *
 * <h2>定义从哪来</h2>
 * {@link com.zyd.game.misc.item.ItemCatalogFile} 读一份版本化的纯文本定义（逐行解析、
 * 报行号、挡重复）。换成数据库实现时只需替换 {@code ItemCatalog}，
 * 调用方与写侧都不用动。
 */
package com.zyd.game.misc.item;

