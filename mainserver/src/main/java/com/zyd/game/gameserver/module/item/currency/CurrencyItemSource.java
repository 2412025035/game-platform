package com.zyd.game.gameserver.module.item.currency;

import com.zyd.game.gameserver.module.item.ItemConfigTables;
import com.zyd.game.gameserver.module.item.JsonlItemCatalog;
import com.zyd.game.misc.item.ItemDefine;
import com.zyd.game.misc.item.ItemType;

/**
 * <b>货币这一种物品的「定义来源」</b>：把 {@code currency.jsonl} 的一行翻成 {@link ItemDefine}。
 *
 * <h2>映射规则（只有货币有这两列）</h2>
 * <ul>
 *   <li>{@code 物品上限} → {@code maxAmount}（0 = 不限）；</li>
 *   <li>{@code 上下架} → {@code using}。</li>
 * </ul>
 *
 * <p><b>为什么映射写在这里，而不是在 {@code JsonlItemCatalog} 里按类型分支</b>：
 * 「货币的上限怎么算」是货币自己的知识。加一种物品（例如材料、碎片）时，
 * 只在它自己的类型包里写一份 {@code Source}，跨类型的 {@code JsonlItemCatalog} 只加一行引用 ——
 * 否则每加一种物品都要回到公共类里加一个 {@code if}。
 *
 * <p><b>并发</b>：无状态（只持一个不可变实例），可共享。
 */
public final class CurrencyItemSource {

    /** 无状态，共享一个实例（供 {@link JsonlItemCatalog#SOURCES} 引用）。 */
    public static final JsonlItemCatalog.Source INSTANCE = new JsonlItemCatalog.Source(
            ItemType.CURRENCY, ItemConfigTables.CURRENCY, CurrencyCatalog::get,
            row -> ((CurrencyConfig) row).id(),
            row -> {
                CurrencyConfig config = (CurrencyConfig) row;
                return new ItemDefine(ItemType.CURRENCY, (int) config.id(),
                        config.limit(), config.using());
            });

    private CurrencyItemSource() {
    }
}
