package com.zyd.game.misc.item;

/**
 * <b>指向一个物品定义</b>（类型 + 定义 id），不含数量。
 *
 * <p><b>为什么不复用 {@link Item}</b>：{@code Item} 要求数量为正 —— 它是「一笔具体的物品」。
 * 溢出的折算目标此刻还没有数量（数量要按比例算），用 {@code Item} 会逼出一个假的数量。
 *
 * @param type     类型
 * @param defineId 定义 id
 */
public record ItemRef(ItemType type, int defineId) {

    public ItemRef {
        if (type == null) {
            throw new IllegalArgumentException("目标物品类型不能为空");
        }
        if (defineId <= 0) {
            throw new IllegalArgumentException("目标物品定义 id 必须为正：" + defineId);
        }
    }

    /** 一行摘要（日志 / 报错用）。 */
    public String summary() {
        return type.storageName() + ":" + defineId;
    }
}
