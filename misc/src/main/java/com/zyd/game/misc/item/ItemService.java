package com.zyd.game.misc.item;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * <b>物品变更的唯一入口</b>：发放、扣减、转移；<b>先把整批校验完，再逐个执行</b>。
 *
 * <h2>为什么必须「先校验后执行」</h2>
 * 一批奖励里第三个物品没定义时，前两个已经写进库了 —— 调用方看到失败就重试，
 * 于是前两个又被发一遍。先把 {@link #grant} 的整批物品校验完，能保证「校验失败 = 一个字节都没写」。
 *
 * <h2>它保证什么、不保证什么</h2>
 * <ul>
 *   <li><b>保证</b>：单个物品的增减是原子 SQL；校验失败不写；上限与不足会被拒绝；</li>
 *   <li><b>不保证</b>：一批多个物品的原子性（中途库故障会半成功）、跨用户原子性、
 *       <b>幂等</b>（同一次请求调两次就是发两次）。</li>
 * </ul>
 *
 * <p><b>不幂等是有意的</b>：可靠发放要求「业务行 + 幂等键」落在同一条 SQL 里，
 * 那是调用方的业务设计（见 `docs/reliable-delivery-design-2026-11-24.md`），
 * 不是这个通用入口能替你决定的。用 {@code requestId} 反复调 {@link #grant}
 * 只会把同一笔奖励发多次。
 *
 * <h2>并发</h2>
 * 无状态（只持注入的目录与存储），可跨线程共享；但<b>一次 {@link ItemChangeContext}
 * 必须在该用户的串行上下文里使用</b> —— 校验读的是快照，两个并发变更会各自基于旧值判断上限。
 */
public final class ItemService {

    private final ItemCatalog catalog;

    private final ItemStore store;

    public ItemService(ItemCatalog catalog, ItemStore store) {
        this.catalog = Objects.requireNonNull(catalog, "catalog");
        this.store = Objects.requireNonNull(store, "store");
    }

    /**
     * 发放。
     *
     * @return {@code SUCCESS} = 全部写入；其它 = 一项都没写
     */
    public ItemResult grant(ItemChangeContext context) {
        Objects.requireNonNull(context, "context");
        ItemResult check = validateGrant(context);
        if (!check.isSuccess()) {
            return check;
        }
        for (Item item : context.mergedItems()) {
            store.add(context.userId(), item.type(), item.defineId(), item.amount());
        }
        context.setFinished();
        return ItemResult.SUCCESS;
    }

    /**
     * 扣减。
     *
     * @return {@code SUCCESS} = 全部扣成功；{@code NOT_ENOUGH} = 持有不足（一项都没扣）；
     *         其它 = 定义问题（一项都没扣）
     */
    public ItemResult reduce(ItemChangeContext context) {
        Objects.requireNonNull(context, "context");
        ItemResult check = validateReduce(context);
        if (!check.isSuccess()) {
            return check;
        }
        // 逐项条件更新：校验通过到执行之间若被并发扣走，subtract 会返回 false。
        // 那时前面的项已经扣了（本方法不承诺跨项原子），所以立刻停下并如实回报「不足」，
        // 由调用方按自己的业务口径补齐 —— 而不是继续扣后面的、留一个更乱的状态。
        for (Item item : context.mergedItems()) {
            if (!store.subtract(context.userId(), item.type(), item.defineId(), item.amount())) {
                context.setFinished();
                return ItemResult.NOT_ENOUGH;
            }
        }
        context.setFinished();
        return ItemResult.SUCCESS;
    }

    /**
     * 转移：从一个用户扣，给另一个用户加。
     *
     * <p><b>先校验双方</b>：来源不足、目标会超上限、任一物品未定义，都在<b>写之前</b>拒绝。
     *
     * @return 同 {@link #reduce}（{@code NOT_ENOUGH} 表示来源不足或扣减时被并发改变）
     */
    public ItemResult transfer(long fromUserId, long toUserId, ItemChangeContext fromContext,
                               ItemChangeContext toContext) {
        Objects.requireNonNull(fromContext, "fromContext");
        Objects.requireNonNull(toContext, "toContext");
        if (fromUserId <= 0 || toUserId <= 0) {
            return ItemResult.PARAM_ERROR;
        }
        if (fromUserId == toUserId) {
            // 转给自己既没有意义，又会让「扣」与「加」互相影响校验结果。
            return ItemResult.PARAM_ERROR;
        }
        if (fromContext.userId() != fromUserId || toContext.userId() != toUserId) {
            throw new IllegalArgumentException("上下文与 userId 不一致：from=" + fromContext.userId()
                    + "/" + fromUserId + " to=" + toContext.userId() + "/" + toUserId);
        }
        ItemResult checkFrom = validateReduce(fromContext);
        if (!checkFrom.isSuccess()) {
            return checkFrom;
        }
        ItemResult checkTo = validateGrant(toContext);
        if (!checkTo.isSuccess()) {
            return checkTo;
        }
        for (Item item : fromContext.mergedItems()) {
            if (!store.subtract(fromUserId, item.type(), item.defineId(), item.amount())) {
                fromContext.setFinished();
                toContext.setFinished();
                return ItemResult.NOT_ENOUGH;
            }
        }
        for (Item item : toContext.mergedItems()) {
            store.add(toUserId, item.type(), item.defineId(), item.amount());
        }
        fromContext.setFinished();
        toContext.setFinished();
        return ItemResult.SUCCESS;
    }

    /**
     * 读某用户的全部持有，按类型分组。
     *
     * <p><b>为什么放在服务层而不是让调用方直接拿 {@link ItemStore}</b>：调用方（admin 命令 /
     * 运维工具）只需要「这个人有什么」，不需要知道「两种类型要各查一次」。把循环留在这里，
     * 将来类型变化时调用方不用跟着改。
     *
     * <p><b>成本</b>：一次调用 = 每种类型一条 {@code SELECT}。这是<b>运维查询</b>，
     * 不在登录/请求主链上；不要在每帧或每条消息里调它。
     *
     * @return 类型 → (定义 id → 持有量)；某一类型没有行时是空表，不是 null
     */
    public Map<ItemType, Map<Integer, Long>> holdings(long userId) {
        if (userId <= 0) {
            throw new IllegalArgumentException("userId 必须为正：" + userId);
        }
        Map<ItemType, Map<Integer, Long>> result = new java.util.LinkedHashMap<>();
        for (ItemType type : ItemType.values()) {
            result.put(type, store.read(userId, type));
        }
        return result;
    }

    /** 校验发放：定义存在、启用、上限。 */
    private ItemResult validateGrant(ItemChangeContext context) {
        context.checkBeforeValidate();
        Map<ItemType, Map<Integer, Long>> holdings = new java.util.HashMap<>();
        ItemResult result = ItemResult.SUCCESS;
        for (Item item : context.mergedItems()) {
            ItemDefine define = catalog.define(item.type(), item.defineId()).orElse(null);
            if (define == null) {
                result = ItemResult.DEFINE_NOT_EXIST;
                break;
            }
            if (!define.using()) {
                result = ItemResult.DEFINE_DISABLED;
                break;
            }
            if (!define.limited()) {
                // 无上限的物品不必读库：少一次查询，也少一个「读到旧值」的机会。
                continue;
            }
            Map<Integer, Long> byId = holdings.computeIfAbsent(item.type(),
                    type -> store.read(context.userId(), type));
            long current = byId.getOrDefault(item.defineId(), 0L);
            if (current > define.maxAmount() - item.amount()) {
                // 写成减法而不是「current + amount > max」：后者在 amount 很大时会溢出成负数，
                // 判断结果反过来（看起来没超）。这里 max - amount 可能是负数，比较仍然正确。
                result = ItemResult.EXCEED_LIMIT;
                break;
            }
        }
        if (!result.isSuccess()) {
            return result;
        }
        context.setValidated();
        return ItemResult.SUCCESS;
    }

    /** 校验扣减：定义存在、启用、持有足够。 */
    private ItemResult validateReduce(ItemChangeContext context) {
        context.checkBeforeValidate();
        Map<ItemType, Map<Integer, Long>> holdings = new java.util.HashMap<>();
        ItemResult result = ItemResult.SUCCESS;
        for (Item item : context.mergedItems()) {
            ItemDefine define = catalog.define(item.type(), item.defineId()).orElse(null);
            if (define == null) {
                result = ItemResult.DEFINE_NOT_EXIST;
                break;
            }
            if (!define.using()) {
                result = ItemResult.DEFINE_DISABLED;
                break;
            }
            Map<Integer, Long> byId = holdings.computeIfAbsent(item.type(),
                    type -> store.read(context.userId(), type));
            long current = byId.getOrDefault(item.defineId(), 0L);
            if (current < item.amount()) {
                result = ItemResult.NOT_ENOUGH;
                break;
            }
        }
        if (!result.isSuccess()) {
            return result;
        }
        context.setValidated();
        return ItemResult.SUCCESS;
    }
}
