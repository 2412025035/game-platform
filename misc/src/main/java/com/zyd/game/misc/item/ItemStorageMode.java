package com.zyd.game.misc.item;

/**
 * <b>一种物品用哪种存储形态</b>（由定义声明，不能按行混用）。
 *
 * <p><b>为什么要有两种</b>：不同物品的正确性要求不一样。货币/积分这类需要完整审计、
 * 且要能追扣到负数的物品，适合「追加流水 + 聚合」；限量品、单物品兑换这类
 * 读多写少、上限要严格守住的物品，适合「单行持有量 + 条件更新」。
 * 强行统一成一种，会让另一类场景付出不该付的代价（读路径变慢，或者多行命令不原子）。
 *
 * <p><b>为什么形态属于定义而不是运行时数据</b>：读路径必须知道该信哪个数。
 * 同一 {@code (UserId, ItemType, DefineId)} 如果一部分行在流水里、一部分在持有量表里，
 * 读的时候就无法判断「合计是多少」——那是两类数据混在一起，不是两种方案并存。
 * 切换形态必须走数据迁移，不能靠改配置。
 */
public enum ItemStorageMode {

    /**
     * 单行持有量（{@code user_item}）。
     *
     * <p>一次读一行，最快；单行条件更新能严格守住上限；
     * 但一条命令改多行会半成功，且幂等只有「最近一次命令」这一层。
     */
    ROW("row"),

    /**
     * 追加流水（{@code user_item_ledger} + 快照压缩）。
     *
     * <p>一次命令的多行写入是单条 INSERT（语句级原子），重放撞唯一键可识别；
     * 余额由流水聚合得到，天然支持负数（欠款）；代价是表会增长、读要走「快照 + 增量」。
     */
    LEDGER("ledger");

    private final String storageName;

    ItemStorageMode(String storageName) {
        this.storageName = storageName;
    }

    /** 配置里的写法。 */
    public String storageName() {
        return storageName;
    }

    /**
     * 解析配置值。
     *
     * @param text 配置里的写法（大小写不敏感）
     * @return 对应形态
     * @throws IllegalArgumentException 不认识的值；消息里列出可选值
     */
    public static ItemStorageMode of(String text) {
        if (text != null) {
            String normalized = text.trim();
            for (ItemStorageMode mode : values()) {
                if (mode.storageName.equalsIgnoreCase(normalized)) {
                    return mode;
                }
            }
        }
        throw new IllegalArgumentException("未知的存储形态「" + text + "」；可选值 row / ledger");
    }
}
