package com.zyd.game.misc.item;

/**
 * <b>物品的种类</b>：货币与道具。
 *
 * <h2>为什么这个值叫 {@code PROP} 而不是 {@code ITEM}</h2>
 * 外层抽象已经叫「物品」({@code Item})，枚举再有一个 {@code ITEM} 会得到
 * {@code Item(ItemType.ITEM)} 这种自我指涉 —— 读的人无法判断「item 是统称还是某一类」。
 * 这里沿用外部工程 {@code MaterialType} 的划分与存储名：{@code currency}（基础货币）
 * 与 {@code prop}（道具）。{@code Item} 是统称，{@code PROP} 是其中一类。
 *
 * <h2>为什么只有两种</h2>
 * 这张表只放「同一个定义 id + 一个数量」就能描述完的东西。碎片、材料在外部分了独立类型，
 * 但它们的<b>存储与增减语义完全相同</b>，第一片先合并为 {@code PROP}；
 * 将来要区分（例如不同的上限规则或独立的日志口径）再按需拆分 —— 拆的时候
 * 存储名只增不改，老数据仍可读。
 *
 * <h2>存储名是契约</h2>
 * {@link #storageName()} 写进数据库的 {@code ItemType} 列。改它等于改数据格式：
 * 已有行会读不到（查询条件对不上），而<b>不会报错</b>。所以值只增不改。
 */
public enum ItemType {

    /** 货币：金币、钻石等；有上限时受定义约束。存储名与外部 {@code MaterialType.CURRENCY} 一致。 */
    CURRENCY("currency"),

    /** 道具：消耗品、材料、碎片等可堆叠物。存储名与外部 {@code MaterialType.PROP} 一致。 */
    PROP("prop");

    private final String storageName;

    ItemType(String storageName) {
        this.storageName = storageName;
    }

    /** 数据库里的值（小写）。 */
    public String storageName() {
        return storageName;
    }

    /**
     * 按存储名解析。
     *
     * @throws IllegalArgumentException 未知类型（数据被写坏或版本不一致）
     */
    public static ItemType ofStorageName(String storageName) {
        if (storageName != null) {
            for (ItemType type : values()) {
                if (type.storageName.equals(storageName.trim())) {
                    return type;
                }
            }
        }
        throw new IllegalArgumentException("未知的物品类型存储名：「" + storageName
                + "」（已知：" + CURRENCY.storageName + " / " + PROP.storageName + "）");
    }
}
