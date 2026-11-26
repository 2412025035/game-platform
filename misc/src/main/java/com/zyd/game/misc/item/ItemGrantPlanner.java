package com.zyd.game.misc.item;

/**
 * <b>发放的计算</b>：给定定义、当前持有量与应发量，算出「实发多少、溢出多少、溢出去哪」。
 *
 * <h2>为什么是纯函数、单独一个类</h2>
 * 这是所有发放路径（在线奖励、邮件领取、GM 发放、离线补偿）都要走的一段判断。
 * 写成纯函数有三个好处：不碰数据库就能穷举边界；同一段逻辑只有一份，不会出现
 * 「活动里按上限截断、邮件里却超发」；错误在用例里就暴露，而不是上线后靠客服发现。
 *
 * <h2>三种「当前持有量」都要能处理</h2>
 * <ul>
 *   <li><b>正常</b>（0 到上限之间）：按剩余空间发放；</li>
 *   <li><b>已超上限</b>（并发多发、或策划调低了上限）：剩余空间按 0 算，全部溢出。
 *       <b>不报错</b> —— 上限被突破是已声明允许的经济偏差（见设计文档 §3.2.4 ③），
 *       发放逻辑必须能继续工作；</li>
 *   <li><b>负数</b>（Bug 追扣形成的欠款）：剩余空间 = 上限 - 负数，比上限还大。
 *       这是对的：欠着 50 的人领 100，应该先还债再计入持有。</li>
 * </ul>
 *
 * <h2>不做什么</h2>
 * 不做校验以外的副作用：不写库、不发邮件、不扣别的物品。邮件与折算目标的落地由调用方
 * （组合根）用它返回的数量去执行，并且必须用同一个 {@code commandId} 保证重放不重复。
 */
public final class ItemGrantPlanner {

    private ItemGrantPlanner() {
    }

    /**
     * 计算一次发放。
     *
     * @param define        物品定义
     * @param currentAmount 当前持有量（允许负数 = 欠款；允许超过上限）
     * @param requested     应发数量（必须为正）
     * @return 计算结果；不变量「实发 + 溢出 = 应发」由 {@link ItemGrantPlan} 保证
     * @throws IllegalArgumentException 定义为 {@code null}、应发量非正
     */
    public static ItemGrantPlan plan(ItemDefine define, long currentAmount, long requested) {
        if (define == null) {
            throw new IllegalArgumentException("物品定义不能为 null（先查 ItemCatalog，查不到不该走到这里）");
        }
        if (requested <= 0) {
            throw new IllegalArgumentException("应发数量必须为正：" + requested);
        }
        if (!define.using()) {
            // 停用的定义不发放：这不是「溢出」，而是整笔不受理，所以 granted=0 且标明原因。
            return new ItemGrantPlan(define.type(), define.id(), requested, 0L, requested,
                    define.overflow().policy(), 0L, null, 0L, true, "定义已停用");
        }

        long room = roomLeft(define, currentAmount);
        long granted = define.limited() ? Math.min(requested, room) : requested;
        long overflow = requested - granted;
        if (overflow == 0) {
            return new ItemGrantPlan(define.type(), define.id(), requested, granted, 0L,
                    define.overflow().policy(), 0L, null, 0L, false, null);
        }

        ItemOverflowRule rule = define.overflow();
        switch (rule.policy()) {
            case REJECT -> {
                return new ItemGrantPlan(define.type(), define.id(), requested, 0L, requested,
                        rule.policy(), 0L, null, 0L, true,
                        "已达上限 " + define.maxAmount() + "，按定义策略整笔拒收");
            }
            case MAIL -> {
                return new ItemGrantPlan(define.type(), define.id(), requested, granted, overflow,
                        rule.policy(), overflow, null, 0L, false, null);
            }
            case CONVERT -> {
                long units = overflow / rule.ratio();
                long remainder = overflow % rule.ratio();
                Item converted = units > 0
                        ? Item.of(rule.target().type(), rule.target().defineId(), units)
                        : null;
                // 余数凑不满一份：按截断丢弃，但必须记下来（否则玩家问「剩下的去哪了」无法回答）。
                return new ItemGrantPlan(define.type(), define.id(), requested, granted, overflow,
                        rule.policy(), 0L, converted, remainder, false, null);
            }
            default -> {
                // CLAMP：溢出直接丢弃，靠 overflow 字段记录数量。
                return new ItemGrantPlan(define.type(), define.id(), requested, granted, overflow,
                        rule.policy(), 0L, null, 0L, false, null);
            }
        }
    }

    /**
     * 剩余空间。
     *
     * <p>超上限时按 0（不返回负数：负数剩余空间会让 {@code min(requested, room)} 变成负数，
     * 于是「实发」是负的，而那是另一个方向的错误）。
     */
    private static long roomLeft(ItemDefine define, long currentAmount) {
        if (!define.limited()) {
            return Long.MAX_VALUE;
        }
        if (currentAmount >= define.maxAmount()) {
            return 0L;
        }
        return define.maxAmount() - currentAmount;
    }
}
