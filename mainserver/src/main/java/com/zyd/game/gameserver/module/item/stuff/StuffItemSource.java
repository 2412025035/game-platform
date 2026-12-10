package com.zyd.game.gameserver.module.item.stuff;

import com.zyd.game.gameserver.module.item.ItemConfigTables;
import com.zyd.game.gameserver.module.item.JsonlItemCatalog;
import com.zyd.game.misc.item.ItemDefine;
import com.zyd.game.misc.item.ItemType;

/**
 * <b>材料这一种物品的「定义来源」</b>：把 {@code stuff.jsonl} 的一行翻成 {@link ItemDefine}。
 *
 * <h2>映射规则</h2>
 * <ul>
 *   <li>{@code maxAmount} 固定 0（不限）—— 材料表<b>没有</b>「持有上限」这一列，
 *       只有「单格堆叠上限」，而两者不是一回事：堆叠是背包的格子怎么装，持有上限是
 *       「一个人最多能有多少」。没有这一列就按「不限」，不能拿堆叠上限取代
 *       （那会让 9999 个堆叠上限变成「最多持有 9999」，语义完全不同）；</li>
 *   <li>{@code 上下架} → {@code using}。</li>
 * </ul>
 *
 * <p><b>为什么映射写在这里</b>：见 {@code CurrencyItemSource} 的同类说明 —— 每种物品的语义
 * 由它自己的类型包负责，跨类型装配层只认 {@link JsonlItemCatalog.Source} 这个形状。
 *
 * <p><b>并发</b>：无状态（只持一个不可变实例），可共享。
 */
public final class StuffItemSource {

    /** 无状态，共享一个实例（供 {@link JsonlItemCatalog#SOURCES} 引用）。 */
    public static final JsonlItemCatalog.Source INSTANCE = new JsonlItemCatalog.Source(
            ItemType.PROP, ItemConfigTables.STUFF, StuffCatalog::get,
            row -> ((StuffConfig) row).id(),
            row -> {
                StuffConfig config = (StuffConfig) row;
                // 材料没有「持有上限」列，只有「单格堆叠上限」—— 两者不是一回事，按不限处理。
                return new ItemDefine(ItemType.PROP, (int) config.id(), 0L, config.using());
            });

    private StuffItemSource() {
    }
}
