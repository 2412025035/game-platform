package com.zyd.game.misc.item;

/**
 * <b>一笔物品</b>：类型 + 定义 id + 数量。
 *
 * <p><b>数量必须为正</b>：负数没有语义（加负等于减，但调用方会以为是加）。
 * 要减少就调 {@code ItemService.reduce}，让「减少」走它自己的校验与结果码。
 *
 * @param type     类型
 * @param defineId 定义 id（来自配置表；{@link ItemCatalog} 能查到才算合法）
 * @param amount   数量（&gt; 0）
 */
public record Item(ItemType type, int defineId, long amount) {

    public Item {
        if (type == null) {
            throw new IllegalArgumentException("物品类型不能为空");
        }
        if (defineId <= 0) {
            throw new IllegalArgumentException("物品定义 id 必须为正：" + defineId);
        }
        if (amount <= 0) {
            throw new IllegalArgumentException("物品数量必须为正（要减少请走 reduce）：" + amount);
        }
    }

    public static Item of(ItemType type, int defineId, long amount) {
        return new Item(type, defineId, amount);
    }

    /** 一行摘要（日志 / 报错用）。 */
    public String summary() {
        return type.storageName() + ":" + defineId + "x" + amount;
    }
}
