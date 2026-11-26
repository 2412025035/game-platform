package com.zyd.game.misc.item;

/**
 * <b>物品定义</b>：一个定义 id 在一个类型下的上限、启停、存储形态与溢出规则。
 *
 * <p><b>上限为什么属于定义而不是调用方</b>：上限是「这个物品最多能有多少」的规则，
 * 每个发放点各写一遍必然漂移；写错的表现是某个活动能突破上限而另一个不能。
 *
 * <p><b>{@code maxAmount = 0} 表示不限制</b>：不用 {@code Long.MAX_VALUE}，
 * 因为它在「当前 + 增量」时容易溢出成负数，而溢出后的判断是反的。
 *
 * <p><b>为什么加 {@code storage} 与 {@code overflow}</b>（2026-11-25）：上限被触碰后
 * 怎么处理、以及这类物品用哪种存储形态，都与「这一类物品的正确性要求」有关
 * （见 {@link ItemStorageMode} 与 {@link ItemOverflowPolicy}）。写在定义里而不是由发放代码
 * 按情形判断 —— 否则同一种物品在不同活动里会有不同行为，而策划以为配的是一条规则。
 *
 * @param type      类型（与 {@code id} 一起构成唯一键：不同类型可以有同名 id）
 * @param id        定义 id（&gt; 0）
 * @param maxAmount 上限；{@code 0} = 不限；&gt;0 = 持有量不得超过
 * @param using     是否启用；停用的定义不允许再发放与扣减
 * @param storage   存储形态（默认 {@link ItemStorageMode#ROW}）
 * @param overflow  溢出规则（默认 {@link ItemOverflowRule#CLAMP}）
 */
public record ItemDefine(ItemType type, int id, long maxAmount, boolean using,
                         ItemStorageMode storage, ItemOverflowRule overflow) {

    public ItemDefine {
        if (type == null) {
            throw new IllegalArgumentException("物品类型不能为空");
        }
        if (id <= 0) {
            throw new IllegalArgumentException("物品定义 id 必须为正：" + id);
        }
        if (maxAmount < 0) {
            throw new IllegalArgumentException("上限不能为负（0 = 不限）：" + maxAmount);
        }
        storage = storage == null ? ItemStorageMode.ROW : storage;
        overflow = overflow == null ? ItemOverflowRule.CLAMP : overflow;
        if (maxAmount == 0 && overflow.policy() != ItemOverflowPolicy.CLAMP) {
            // 不限上限的物品永远不会溢出；配了策略等于「以为配了、其实用不上」。
            throw new IllegalArgumentException("定义 " + type.storageName() + "." + id
                    + " 没有上限（maxAmount=0），不应配溢出策略 " + overflow.policy().configName()
                    + "：不限上限就不会溢出");
        }
    }

    /**
     * 旧版构造（只给上限与启用状态）：存储形态 {@link ItemStorageMode#ROW}、溢出 {@link ItemOverflowRule#CLAMP}。
     *
     * <p>保留它是为了让「上限 + 启用」这两件事的调用方（含既有用例）不必关心存储形态。
     *
     * @param type      类型
     * @param id        定义 id
     * @param maxAmount 上限
     * @param using     是否启用
     */
    public ItemDefine(ItemType type, int id, long maxAmount, boolean using) {
        this(type, id, maxAmount, using, ItemStorageMode.ROW, ItemOverflowRule.CLAMP);
    }

    public static ItemDefine unlimited(ItemType type, int id) {
        return new ItemDefine(type, id, 0L, true);
    }

    public ItemDefine withMaxAmount(long newMaxAmount) {
        // 改成「不限」时溢出策略必须回到默认：否则会撞上构造期那条「不限就别配策略」。
        ItemOverflowRule rule = newMaxAmount == 0 && overflow.policy() != ItemOverflowPolicy.CLAMP
                ? ItemOverflowRule.CLAMP
                : overflow;
        return new ItemDefine(type, id, newMaxAmount, using, storage, rule);
    }

    public ItemDefine disabled() {
        return new ItemDefine(type, id, maxAmount, false, storage, overflow);
    }

    /** 是否有上限。 */
    public boolean limited() {
        return maxAmount > 0;
    }
}
