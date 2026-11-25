package com.zyd.game.misc.item;

/**
 * <b>某个物品当前的持有量</b>。
 *
 * @param defineId 定义 id
 * @param amount   持有量（&gt;= 0；0 表示已清零，行可能仍在库里）
 */
public record ItemHolding(int defineId, long amount) {

    public ItemHolding {
        if (defineId <= 0) {
            throw new IllegalArgumentException("物品定义 id 必须为正：" + defineId);
        }
        if (amount < 0) {
            throw new IllegalArgumentException("持有量不能为负：" + amount);
        }
    }
}
