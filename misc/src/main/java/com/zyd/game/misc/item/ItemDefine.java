package com.zyd.game.misc.item;

/**
 * <b>物品定义</b>：一个定义 id 在一个类型下的上限与启停。
 *
 * <p><b>上限为什么属于定义而不是调用方</b>：上限是「这个物品最多能有多少」的规则，
 * 每个发放点各写一遍必然漂移；写错的表现是某个活动能突破上限而另一个不能。
 *
 * <p><b>{@code maxAmount = 0} 表示不限制</b>：不用 {@code Long.MAX_VALUE}，
 * 因为它在「当前 + 增量」时容易溢出成负数，而溢出后的判断是反的。
 *
 * @param type      类型（与 {@code id} 一起构成唯一键：不同类型可以有同名 id）
 * @param id        定义 id（&gt; 0）
 * @param maxAmount 上限；{@code 0} = 不限；&gt;0 = 持有量不得超过
 * @param using     是否启用；停用的定义不允许再发放与扣减
 */
public record ItemDefine(ItemType type, int id, long maxAmount, boolean using) {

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
    }

    public static ItemDefine unlimited(ItemType type, int id) {
        return new ItemDefine(type, id, 0L, true);
    }

    public ItemDefine withMaxAmount(long newMaxAmount) {
        return new ItemDefine(type, id, newMaxAmount, using);
    }

    public ItemDefine disabled() {
        return new ItemDefine(type, id, maxAmount, false);
    }

    /** 是否有上限。 */
    public boolean limited() {
        return maxAmount > 0;
    }
}
