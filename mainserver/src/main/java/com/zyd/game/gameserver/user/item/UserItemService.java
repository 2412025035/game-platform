package com.zyd.game.gameserver.user.item;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import com.zyd.game.misc.item.Item;
import com.zyd.game.misc.item.ItemCatalog;
import com.zyd.game.misc.item.ItemDefine;
import com.zyd.game.misc.item.ItemResult;
import com.zyd.game.misc.item.ItemStorageMode;
import com.zyd.game.misc.item.ItemType;

/**
 * <b>用户物品写入的唯一入口</b>：发放、扣减、转移；<b>先把整批校验完，再执行</b>。
 *
 * <p><b>为什么在游戏服、为什么按用户</b>：库存是玩家资产，写入必须落在「该用户的串行上下文」里
 * （Actor / 会话 lane），否则两个并发变更各自基于旧快照判断上限，谁也不会报错。
 *
 * <h2>三个东西各管一件事（2026-11-26 定案）</h2>
 * <ul>
 *   <li><b>余额</b>（{@link ItemStore} / {@code user_item}）—— 权威，读路径与上限校验都看它；</li>
 *   <li><b>命令记录</b>（{@link ItemCommandRecordStore}）—— <b>判重的唯一依据</b>，
 *       与物品形态无关：没有它，没有流水的物品（形态 R）重试就会重复发放；</li>
 *   <li><b>审计流水</b>（{@link ItemAuditStore} / {@code user_item_ledger}）—— 只给声明
 *       {@link ItemStorageMode#LEDGER} 的物品记，回答「这条命令改了什么」。</li>
 * </ul>
 * 执行顺序：判重 → 写余额 → 记流水 → 记命令记录。失败窗口是「余额已改、记录/流水缺失」，
 * 选它的理由见 {@code docs/config-strategy.md} 与 {@code com.zyd.game.misc.storage} 的包说明。
 *
 * <h2>判重语义</h2>
 * 同一条命令（{@code changeSetId}）重试：查到记录且载荷一致 → 直接返回<b>原结果</b>，
 * 不写余额；载荷不同 → {@link ItemCommandConflictException}。
 * 只记成功：被拒绝的命令没有改资产，重新求值不会重复发放。
 *
 * <h2>为什么必须「先校验后执行」</h2>
 * 一批奖励里第三个物品没定义时，前两个已经写进库了 —— 调用方看到失败就重试，
 * 于是前两个又被发一遍。先把整批校验完，能保证「校验失败 = 一个字节都没写」。
 *
 * <h2>并发</h2>
 * 无状态（只持注入的目录与存储），可跨线程共享；但<b>一次 {@link ItemChangeContext}
 * 必须在该用户的串行上下文里使用</b>。
 */
public final class UserItemService {

    private final ItemCatalog catalog;

    private final ItemStore store;

    /** 审计流水；{@code null} = 本进程没有审计物品。 */
    private final ItemAuditStore auditStore;

    /** 命令记录（判重）；{@code null} = 不做判重（只用于用例 / 无物品库的演算）。 */
    private final ItemCommandRecordStore commandStore;

    /** 不做判重的构造（用例 / 演算）；生产必须传命令记录。 */
    public UserItemService(ItemCatalog catalog, ItemStore store) {
        this(catalog, store, null, null);
    }

    /**
     * @param auditStore   审计流水；定义里出现 {@code LEDGER} 物品时必须非空
     * @param commandStore 命令记录（判重）；生产必须非空，否则重试会重复发放
     */
    public UserItemService(ItemCatalog catalog, ItemStore store, ItemAuditStore auditStore,
                           ItemCommandRecordStore commandStore) {
        this.catalog = Objects.requireNonNull(catalog, "catalog");
        this.store = Objects.requireNonNull(store, "store");
        this.auditStore = auditStore;
        this.commandStore = commandStore;
    }

    /**
     * 发放。
     *
     * @return {@code SUCCESS} = 全部写入（或这条命令之前已经成功过）；其它 = 一项都没写
     */
    public ItemResult grant(ItemChangeContext context) {
        Objects.requireNonNull(context, "context");
        Plan plan = plan(context, true);
        if (!plan.result().isSuccess()) {
            return plan.result();
        }
        ItemCommand command = fullCommand(context, plan, true);
        ItemResult replayed = replayResult(command);
        if (replayed != null) {
            context.setFinished();
            return replayed;
        }
        for (Item item : plan.rowItems()) {
            store.add(context.userId(), item.type(), item.defineId(), item.amount());
        }
        for (ItemCommand.Delta delta : plan.deltas()) {
            store.add(context.userId(), delta.type(), delta.defineId(), delta.delta());
        }
        if (plan.audited()) {
            requireAuditStore().record(auditedCommand(context, plan));
        }
        saveRecord(command);
        context.setFinished();
        return ItemResult.SUCCESS;
    }

    /**
     * 扣减。
     *
     * @return {@code SUCCESS} = 全部扣成功（或这条命令之前已经成功过）；
     *         {@code NOT_ENOUGH} = 持有不足（一项都没扣）；其它 = 定义问题
     */
    public ItemResult reduce(ItemChangeContext context) {
        Objects.requireNonNull(context, "context");
        Plan plan = plan(context, false);
        if (!plan.result().isSuccess()) {
            return plan.result();
        }
        ItemCommand command = fullCommand(context, plan, false);
        ItemResult replayed = replayResult(command);
        if (replayed != null) {
            context.setFinished();
            return replayed;
        }
        // 逐项条件更新：校验通过到执行之间若被并发扣走，subtract 会返回 false。
        // 那时前面的项已经扣了（本路径不承诺跨项原子），所以立刻停下并如实回报「不足」。
        for (Item item : plan.rowItems()) {
            if (!store.subtract(context.userId(), item.type(), item.defineId(), item.amount())) {
                context.setFinished();
                return ItemResult.NOT_ENOUGH;
            }
        }
        for (ItemCommand.Delta delta : plan.deltas()) {
            // 流水里存的是负增量；单行表的扣减接口要正数。
            if (!store.subtract(context.userId(), delta.type(), delta.defineId(), -delta.delta())) {
                context.setFinished();
                return ItemResult.NOT_ENOUGH;
            }
        }
        if (plan.audited()) {
            requireAuditStore().record(auditedCommand(context, plan));
        }
        saveRecord(command);
        context.setFinished();
        return ItemResult.SUCCESS;
    }

    /**
     * 转移：从一个用户扣，给另一个用户加。
     *
     * <p><b>先校验双方</b>：来源不足、目标会超上限、任一物品未定义，都在<b>写之前</b>拒绝。
     * 两侧各自判重与执行；<b>跨用户不是一个原子边界</b>。
     *
     * @return 同 {@link #reduce}
     */
    public ItemResult transfer(long fromUserId, long toUserId, ItemChangeContext fromContext,
                               ItemChangeContext toContext) {
        Objects.requireNonNull(fromContext, "fromContext");
        Objects.requireNonNull(toContext, "toContext");
        if (fromUserId <= 0 || toUserId <= 0) {
            return ItemResult.PARAM_ERROR;
        }
        if (fromUserId == toUserId) {
            return ItemResult.PARAM_ERROR;
        }
        if (fromContext.userId() != fromUserId || toContext.userId() != toUserId) {
            throw new IllegalArgumentException("上下文与 userId 不一致：from=" + fromContext.userId()
                    + "/" + fromUserId + " to=" + toContext.userId() + "/" + toUserId);
        }
        Plan fromPlan = plan(fromContext, false);
        if (!fromPlan.result().isSuccess()) {
            return fromPlan.result();
        }
        Plan toPlan = plan(toContext, true);
        if (!toPlan.result().isSuccess()) {
            return toPlan.result();
        }

        if (replayResult(fullCommand(fromContext, fromPlan, false)) == null) {
            for (Item item : fromPlan.rowItems()) {
                if (!store.subtract(fromUserId, item.type(), item.defineId(), item.amount())) {
                    fromContext.setFinished();
                    toContext.setFinished();
                    return ItemResult.NOT_ENOUGH;
                }
            }
            for (ItemCommand.Delta delta : fromPlan.deltas()) {
                if (!store.subtract(fromUserId, delta.type(), delta.defineId(), -delta.delta())) {
                    fromContext.setFinished();
                    toContext.setFinished();
                    return ItemResult.NOT_ENOUGH;
                }
            }
            if (fromPlan.audited()) {
                requireAuditStore().record(auditedCommand(fromContext, fromPlan));
            }
            saveRecord(fullCommand(fromContext, fromPlan, false));
        }
        if (replayResult(fullCommand(toContext, toPlan, true)) == null) {
            for (Item item : toPlan.rowItems()) {
                store.add(toUserId, item.type(), item.defineId(), item.amount());
            }
            for (ItemCommand.Delta delta : toPlan.deltas()) {
                store.add(toUserId, delta.type(), delta.defineId(), delta.delta());
            }
            if (toPlan.audited()) {
                requireAuditStore().record(auditedCommand(toContext, toPlan));
            }
            saveRecord(fullCommand(toContext, toPlan, true));
        }
        fromContext.setFinished();
        toContext.setFinished();
        return ItemResult.SUCCESS;
    }

    /**
     * 读某用户的全部持有，按类型分组。
     *
     * <p><b>读的是余额表（权威）</b>，不读流水、也不读命令记录。
     *
     * @return 类型 → (定义 id → 持有量)；某一类型没有行时是空表，不是 null
     */
    public Map<ItemType, Map<Integer, Long>> holdings(long userId) {
        if (userId <= 0) {
            throw new IllegalArgumentException("userId 必须为正：" + userId);
        }
        Map<ItemType, Map<Integer, Long>> result = new LinkedHashMap<>();
        for (ItemType type : ItemType.values()) {
            result.put(type, store.read(userId, type));
        }
        return result;
    }

    // ---------------------------------------------------------------- 校验与执行

    /**
     * 一次变更的执行计划：校验通过后才知道哪些项要额外记审计。
     *
     * @param result   校验结论；不成功时其它字段为空
     * @param rowItems 只写余额的物品（形态 R）
     * @param deltas   余额 + 审计的物品（形态 L）；发放为正、扣减为负
     */
    private record Plan(ItemResult result, List<Item> rowItems, List<ItemCommand.Delta> deltas) {

        boolean audited() {
            return !deltas.isEmpty();
        }
    }

    /** 校验整批，并决定哪些项要记审计。 */
    private Plan plan(ItemChangeContext context, boolean grant) {
        context.checkBeforeValidate();
        Map<ItemType, Map<Integer, Long>> holdings = new HashMap<>();
        List<Item> rowItems = new ArrayList<>();
        List<ItemCommand.Delta> deltas = new ArrayList<>();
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
            if (define.storage() == ItemStorageMode.LEDGER) {
                requireAuditStore();
                // 有审计的物品必须有判重：没有命令记录就没有「重试不重复发放」的依据。
                requireCommandStore();
                deltas.add(new ItemCommand.Delta(item.type(), item.defineId(),
                        grant ? item.amount() : -item.amount()));
            } else {
                rowItems.add(item);
            }

            // 余额权威：上限与「够不够」都读余额表。
            if (grant) {
                if (!define.limited()) {
                    continue;
                }
                long current = currentOf(context.userId(), item, holdings);
                if (current > define.maxAmount() - item.amount()) {
                    result = ItemResult.EXCEED_LIMIT;
                    break;
                }
            } else {
                long current = currentOf(context.userId(), item, holdings);
                if (current < item.amount()) {
                    result = ItemResult.NOT_ENOUGH;
                    break;
                }
            }
        }

        if (!result.isSuccess()) {
            return new Plan(result, List.of(), List.of());
        }
        context.setValidated();
        return new Plan(ItemResult.SUCCESS, rowItems, deltas);
    }

    /** 读当前持有（余额表，权威）；同一条命令里同类型只读一次。 */
    private long currentOf(long userId, Item item, Map<ItemType, Map<Integer, Long>> cache) {
        Map<Integer, Long> byId = cache.computeIfAbsent(item.type(),
                type -> store.read(userId, type));
        return byId.getOrDefault(item.defineId(), 0L);
    }

    /** 审计流水用的命令：<b>只含审计物品</b>（流水里不该出现没声明审计的物品）。 */
    private static ItemCommand auditedCommand(ItemChangeContext context, Plan plan) {
        return new ItemCommand(context.changeSetId(), context.userId(), context.reason(), plan.deltas());
    }

    /** 判重用的命令：<b>覆盖整条命令</b>（含形态 R 的物品），按方向补符号。 */
    private static ItemCommand fullCommand(ItemChangeContext context, Plan plan, boolean grant) {
        List<ItemCommand.Delta> deltas = new ArrayList<>(plan.deltas().size() + plan.rowItems().size());
        deltas.addAll(plan.deltas());
        for (Item item : plan.rowItems()) {
            deltas.add(new ItemCommand.Delta(item.type(), item.defineId(),
                    grant ? item.amount() : -item.amount()));
        }
        return new ItemCommand(context.changeSetId(), context.userId(), context.reason(), deltas);
    }

    /**
     * 判重：查到记录且载荷一致 → 返回<b>原结果</b>；载荷不同 → 抛冲突。
     *
     * @return {@code null} = 没做过，继续执行
     */
    private ItemResult replayResult(ItemCommand command) {
        if (commandStore == null) {
            return null;
        }
        Optional<ItemCommandRecordStore.Record> existing =
                commandStore.find(command.userId(), command.commandId());
        if (existing.isEmpty()) {
            return null;
        }
        ItemCommandRecordStore.Record record = existing.get();
        String digest = ItemCommandDigests.digestOf(command);
        if (!digest.equals(record.payloadDigest())) {
            throw new ItemCommandConflictException(command.commandId(),
                    "同一个 commandId「" + command.commandId() + "」的载荷与已执行的那次不同："
                            + "已执行=" + record.payloadDigest() + "，本次=" + digest
                            + "。命令身份不能被复用 —— 换一个 commandId 重新提交");
        }
        try {
            return ItemResult.valueOf(record.result());
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("命令记录「" + command.commandId() + "」里的结论「"
                    + record.result() + "」本版本不认识（记录由更新版本写入？）", e);
        }
    }

    private void saveRecord(ItemCommand command) {
        if (commandStore == null) {
            return;
        }
        commandStore.save(new ItemCommandRecordStore.Record(command.commandId(), command.userId(),
                ItemCommandDigests.digestOf(command), ItemResult.SUCCESS.name(),
                System.currentTimeMillis()));
    }

    private ItemAuditStore requireAuditStore() {
        if (auditStore == null) {
            throw new IllegalStateException("本进程没有装配 ItemAuditStore（审计流水）："
                    + "有物品定义声明了 LEDGER 形态，这是装配漏了 —— 不是「这个物品不存在」");
        }
        return auditStore;
    }

    private ItemCommandRecordStore requireCommandStore() {
        if (commandStore == null) {
            throw new IllegalStateException("本进程没有装配 ItemCommandRecordStore（命令记录）："
                    + "没有它就没有判重依据，重试会重复发放");
        }
        return commandStore;
    }
}
