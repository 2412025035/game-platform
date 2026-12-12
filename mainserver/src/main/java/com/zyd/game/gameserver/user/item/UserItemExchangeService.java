package com.zyd.game.gameserver.user.item;

import com.zyd.game.misc.item.Item;
import com.zyd.game.misc.item.ItemCatalog;
import com.zyd.game.misc.item.ItemChangeReason;
import com.zyd.game.misc.item.ItemDefine;
import com.zyd.game.misc.item.ItemResult;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * <b>同用户兑换（扣 A 得 B）</b>：把「扣」和「发」组合成一次业务操作，<b>物品层不新增兑换代码</b>。
 *
 * <h2>为什么是两条命令，而不是一条「混合正负」的命令</h2>
 * {@link ItemChangeContext} 的方向是<b>整批一个方向</b>（{@code grant} 全加、{@code reduce} 全减），
 * 一条命令里同时写正负根本没有表达方式。更重要的是：物品层的判重是<b>二值</b>的
 * （「这条命令做过 / 没做过」，见 {@link ItemCommandRecordStore}），
 * 一旦一条命令能混合正负，它失败时就会留下<b>没有任何记录能描述的半成品</b> ——
 * 事后既不知道该补哪一半，也不知道该退哪一半。
 *
 * <p>拆成两条各自幂等的命令之后，每一步都有独立的持久事实（{@code user_item_command} 里
 * {@code <exchangeId>:d} / {@code <exchangeId>:g} 两行），半成品就变成
 * 「有一条、缺另一条」这种<b>可查、可续做</b>的形态，而不是一个坏状态。
 *
 * <h2>没有新表、没有新状态机</h2>
 * 兑换单不落库：<b>命令记录本身就是兑换单</b>。{@code exchangeId} 是业务单号，
 * 拼上后缀就是两条命令的身份；「扣了没发」= 命令表里只有 {@code :d} 没有 {@code :g}。
 * 运维 / 对账按这两个前缀查即可（{@code SELECT ... WHERE CommandId LIKE '<单号>:%'}）。
 * 代价与命令记录同源：<b>保留期必须覆盖允许的重试窗口</b>，否则 {@code :d} 被清掉之后
 * 重试会被当成新命令、重复扣。
 *
 * <h2>执行顺序与失败窗口</h2>
 * <ol>
 *   <li><b>先查两侧命令记录</b>：都命中 → 直接 {@link ItemExchangeResult.Outcome#COMPLETE}。
 *       这一步放在最前面，是因为「余额不足」的判断会随余额变化 —— 已经做完的单子若因为
 *       玩家花掉了剩下的钱而被判成 {@code NOT_ENOUGH}，就成了「做完了还报失败」；</li>
 *   <li><b>发放侧定义预检</b>：定义不存在 / 停用（配置错误，重试无用）在<b>扣减之前</b>挡住，
 *       这样最常见的半成品原因不会落到「扣了发不出」；</li>
 *   <li><b>扣减</b>：{@link UserItemService#reduce} 内部已先校验整批持有量，再逐项扣；</li>
 *   <li><b>发放</b>：{@link UserItemService#grant}。</li>
 * </ol>
 * 第 3 步成功、第 4 步失败（或中间崩溃）→ {@link ItemExchangeResult.Outcome#DEDUCTED_ONLY}，
 * <b>重试补发即可闭合</b>。第 4 步仍可能因「上限已满且策略是 {@code reject}」而被拒 ——
 * 这一点无法在扣减前完全预判（预判要复制一遍溢出策略，配置一改就会与
 * {@link com.zyd.game.misc.item.ItemGrantPlanner} 漂移），所以如实回报而不是假装原子。
 *
 * <h2>为什么不做自动补偿（发不出去就把扣的退回去）</h2>
 * 补偿本身又是一条物品命令，它同样可能失败，于是从「半成品」变成「两个半成品」。
 * 没有事务的前提下，能自动闭合的只有<b>重试同一份意图</b>；要不要退、退多少是业务判断，
 * 必须由调用方（或人工）决定。这也正是 §13.8「游戏服不开事务」的代价所在。
 *
 * <h2>并发与调用位置</h2>
 * 无状态，可共享；但<b>必须在目标用户的串行上下文里调用</b> —— 两步之间不能被同用户的
 * 其它写入插入（插入一次扣减会让发放按更少的余额算上限，插入一次发放会让扣减按更少的余额判不足）。
 *
 * <p><b>本类只处理同用户</b>：跨用户转移的守恒与补偿是另一件事（见 {@code UserItemService#transfer}）。
 */
public final class UserItemExchangeService {

    /**
     * 已有命令记录不足以证明整张兑换单的原始意图，禁止自动续做；调用方应转人工对账。
     * 它与普通 {@link IllegalStateException}（例如装配漏了审计存储）分开，避免把后者误报成账目异常。
     */
    static final class RecoveryException extends IllegalStateException {

        RecoveryException(String message) {
            super(message);
        }
    }

    /**
     * 扣减命令的 id 后缀。
     */
    public static final String DEDUCT_SUFFIX = ":d";

    /**
     * 发放命令的 id 后缀。
     */
    public static final String GRANT_SUFFIX = ":g";

    /**
     * 业务单号的最大长度：{@code user_item_command.CommandId} 是 {@code VARCHAR(64)}，
     * 后缀占 2 个字符，所以单号最多 62 —— 超了会在写库时被截断 / 报错，
     * 而报错点会指向数据库而不是这里。
     */
    private static final int MAX_EXCHANGE_ID_LENGTH = 64 - DEDUCT_SUFFIX.length();

    /**
     * 与 {@link ItemChangeContext} 同一字符集（它拼出来的两个 id 要能被它接受）。
     */
    private static final Pattern EXCHANGE_ID =
            Pattern.compile("[A-Za-z0-9._:-]{1," + MAX_EXCHANGE_ID_LENGTH + "}");

    private final ItemCatalog catalog;

    private final UserItemService itemService;

    /**
     * 命令记录：<b>必须与 {@code itemService} 用的同一个</b>。
     *
     * <p>它在这里只做一件事：回答「这一步早前做过没有」，从而在重试时<b>不重新求值</b>
     * （重新求值会把「余额已经变了」误判成「不足 / 超限」）。给两个不同的 store 等于
     * 让「兑换看到的历史」与「写路径判重用的历史」分裂。
     */
    private final ItemCommandRecordStore commandStore;

    /**
     * @param catalog      物品定义目录（发放侧预检用）
     * @param itemService  物品写服务
     * @param commandStore 命令记录，必须与 {@code itemService} 同一个；不能为 {@code null}
     */
    public UserItemExchangeService(ItemCatalog catalog, UserItemService itemService,
                                   ItemCommandRecordStore commandStore) {
        this.catalog = Objects.requireNonNull(catalog, "catalog");
        this.itemService = Objects.requireNonNull(itemService, "itemService");
        this.commandStore = Objects.requireNonNull(commandStore,
                "commandStore 不能为 null：没有它，重试无法区分「没做过」与「做过了」——"
                        + "余额变了之后重试会被误判成不足 / 超限");
    }

    /**
     * 兑换单的扣减命令 id（对账 / 排障按它查 {@code user_item_command}）。
     *
     * @throws IllegalArgumentException 单号为空或超出长度 / 字符集
     */
    public static String deductCommandId(String exchangeId) {
        return requireExchangeId(exchangeId) + DEDUCT_SUFFIX;
    }

    /**
     * 兑换单的发放命令 id。
     *
     * @throws IllegalArgumentException 单号为空或超出长度 / 字符集
     */
    public static String grantCommandId(String exchangeId) {
        return requireExchangeId(exchangeId) + GRANT_SUFFIX;
    }

    /**
     * 这一步早前已执行时，确认本次载荷与当时一致。
     *
     * <p>摘要口径必须与写路径一致（{@link UserItemService} 用的是「原始意图 + 方向补符号」），
     * 否则「重试」会被误判成「换了载荷」。
     */
    private static void verifyPayload(String commandId, String exchangeId,
                                      ItemCommandRecordStore.Record record, String digest) {
        if (digest.equals(record.payloadDigest())) {
            return;
        }
        throw new ItemCommandConflictException(commandId, "兑换单「" + exchangeId + "」的这一步"
                + "（" + commandId + "）已经执行过，但本次载荷与当时不同：已执行="
                + record.payloadDigest() + "，本次=" + digest
                + "。同一个单号不能配两份清单 —— 换一个 exchangeId 重新提交");
    }

    /**
     * 命令摘要：与写路径同口径（同一批合并后的物品，按方向补符号）。
     */
    private static String digestOf(long userId, List<Item> mergedItems, boolean grant) {
        return ItemCommandDigests.digestOf(userId, ItemChangeReason.EXCHANGE,
                deltasOf(mergedItems, grant));
    }

    /** 整单摘要：扣减侧与发放侧都包括，写入 {@code :d} 记录。 */
    private static String digestOfExchange(long userId, List<Item> deductItems,
                                           List<Item> grantItems) {
        return ItemCommandDigests.digestOfExchange(userId, deltasOf(deductItems, false),
                deltasOf(grantItems, true));
    }

    private static List<ItemCommand.Delta> deltasOf(List<Item> items, boolean grant) {
        List<ItemCommand.Delta> deltas = new ArrayList<>(items.size());
        for (Item item : items) {
            deltas.add(new ItemCommand.Delta(item.type(), item.defineId(),
                    grant ? item.amount() : -item.amount()));
        }
        return deltas;
    }

    private static String requireExchangeId(String exchangeId) {
        if (exchangeId == null || !EXCHANGE_ID.matcher(exchangeId).matches()) {
            throw new IllegalArgumentException("exchangeId 只允许 1~" + MAX_EXCHANGE_ID_LENGTH
                    + " 个 [A-Za-z0-9._:-]（实际「" + exchangeId + "」）：它会被拼成两条命令 id"
                    + "（+" + DEDUCT_SUFFIX + " / +" + GRANT_SUFFIX + "），总长必须落在"
                    + " user_item_command.CommandId 的 64 个字符内");
        }
        return exchangeId;
    }

    /**
     * 兑换：先扣 {@code deduct}，再发 {@code grant}。
     *
     * <p><b>可重入</b>：同一个 {@code exchangeId} 再调一次，只会补做没完成的那一步；
     * 两步都完成时直接返回 {@link ItemExchangeResult.Outcome#COMPLETE}，
     * 不读余额、不重新求值。
     *
     * <p><b>载荷不可换</b>：同一个单号配了不同的物品清单 → {@link ItemCommandConflictException}
     * （沿用物品层的口径：命令身份不能被复用）。
     *
     * @param userId     目标用户
     * @param exchangeId 业务单号（1~62 个 {@code [A-Za-z0-9._:-]}）
     * @param deduct     要扣的物品（至少一件）
     * @param grant      要发的物品（至少一件）
     * @return 整单结论；{@link ItemExchangeResult#nothingWritten()} 为真时一个字节都没写
     * @throws IllegalArgumentException     参数形态不合法（调用方错误，重试无用）
     * @throws ItemCommandConflictException 同一个单号换了载荷
     * @throws IllegalStateException        发放已记录、扣减没有（数据异常，不能重做扣减）
     */
    public ItemExchangeResult exchange(long userId, String exchangeId, List<Item> deduct,
                                       List<Item> grant) {
        if (userId <= 0) {
            throw new IllegalArgumentException("userId 必须为正：" + userId);
        }
        String base = requireExchangeId(exchangeId);
        if (deduct == null || deduct.isEmpty()) {
            throw new IllegalArgumentException("兑换必须给出「扣什么」：扣减清单为空（单号「" + base + "」）");
        }
        if (grant == null || grant.isEmpty()) {
            throw new IllegalArgumentException("兑换必须给出「得什么」：发放清单为空（单号「" + base + "」）");
        }

        String deductId = base + DEDUCT_SUFFIX;
        String grantId = base + GRANT_SUFFIX;
        // 两个上下文各自绑定自己的命令 id：方向、原因、身份都由物品层校验，本类不再复制一套。
        ItemChangeContext deductContext =
                ItemChangeContext.of(userId, ItemChangeReason.EXCHANGE, deductId, deduct);
        ItemChangeContext grantContext =
                ItemChangeContext.of(userId, ItemChangeReason.EXCHANGE, grantId, grant);
        List<Item> deductItems = deductContext.mergedItems();
        List<Item> grantItems = grantContext.mergedItems();

        Optional<ItemCommandRecordStore.Record> deductRecord = commandStore.find(userId, deductId);
        Optional<ItemCommandRecordStore.Record> grantRecord = commandStore.find(userId, grantId);
        if (grantRecord.isPresent() && deductRecord.isEmpty()) {
            // 发放记录比扣减记录活得久只可能是数据被改动过（保留期按时间清，后写的先没是不可能的）。
            // 这时重做扣减会变成重复扣，所以只能停下来让人核对。
            throw new RecoveryException("兑换单「" + base + "」的发放命令已记录，扣减命令却没有："
                    + "不能重做扣减（会重复扣），请按 " + grantId + " / " + deductId
                    + " 查 user_item_command 与 user_item_ledger 人工核对");
        }

        String deductDigest = digestOf(userId, deductItems, false);
        String grantDigest = digestOf(userId, grantItems, true);
        String exchangeDigest = digestOfExchange(userId, deductItems, grantItems);

        // :d 有两种历史形态：新版存整单摘要（同时锁定 :g），旧版只存扣减侧摘要。
        // 旧版且 :g 已存在时，两侧各自验摘要仍能证明整单一致；旧版但 :g 缺失时则不行 ——
        // 无法知道当年打算发什么，继续补发会给「同单号换奖励」开门，只能转人工。
        if (deductRecord.isPresent()) {
            ItemCommandRecordStore.Record record = deductRecord.get();
            if (!exchangeDigest.equals(record.payloadDigest())) {
                if (!deductDigest.equals(record.payloadDigest())) {
                    // 新版 :d 存的是整单摘要，因此扣/发任一侧被换都会落在这里；旧版 :d 只存
                    // 扣减摘要，扣减侧被换也同样落在这里。无法也不必区分具体是哪一侧：
                    // 能确定的是「本次整单意图与已经扣减的那一次不是同一份」。
                    throw new ItemCommandConflictException(deductId, "兑换单「" + base
                            + "」的整单意图（扣减清单 + 发放清单）与已执行的扣减记录不一致："
                            + "已记录=" + record.payloadDigest() + "，本次整单=" + exchangeDigest
                            + "，本次扣减=" + deductDigest
                            + "。同一个 exchangeId 不能配两份清单；不要换新单号重提（会再次扣减），"
                            + "请人工核对 " + deductId + " / " + grantId);
                }
                if (grantRecord.isEmpty()) {
                    throw new RecoveryException("兑换单「" + base + "」的扣减记录只覆盖扣减清单，"
                            + "且发放尚未完成：无法证明本次发放清单就是当时的意图，已停止自动补发。"
                            + "请按 " + deductId + " / " + grantId + " 查命令记录与审计流水并人工核对；"
                            + "不要换 exchangeId 重新提交（会再次扣减）");
                }
            }
        }

        // 两侧都已记录 = 整单早前就做完了。必须在这里直接返回，**不能**再走下面的预检：
        // 定义后来被停用、余额后来被花掉，都不该让一笔已经完成的兑换变成「扣了没发 / 不足」。
        if (deductRecord.isPresent() && grantRecord.isPresent()) {
            verifyPayload(grantId, base, grantRecord.get(), grantDigest);
            return new ItemExchangeResult(ItemExchangeResult.Outcome.COMPLETE, ItemResult.SUCCESS,
                    ItemResult.SUCCESS);
        }

        // 发放侧定义预检：配置错误（重试无用）必须在扣减之前挡住，否则扣了发不出。
        ItemResult precheck = checkGrantDefines(grantItems);
        if (!precheck.isSuccess()) {
            if (deductRecord.isPresent()) {
                // 扣减是早前某次已经记下的账，这次只是补发失败：结论仍是「扣了没发」。
                return new ItemExchangeResult(ItemExchangeResult.Outcome.DEDUCTED_ONLY,
                        ItemResult.SUCCESS, precheck);
            }
            return new ItemExchangeResult(ItemExchangeResult.Outcome.REJECTED, null, precheck);
        }

        ItemResult deductResult = ItemResult.SUCCESS;
        if (deductRecord.isEmpty()) {
            deductResult = itemService.reduce(deductContext, exchangeDigest);
            if (!deductResult.isSuccess()) {
                ItemExchangeResult.Outcome outcome = deductResult == ItemResult.NOT_ENOUGH
                        ? ItemExchangeResult.Outcome.NOT_ENOUGH
                        : ItemExchangeResult.Outcome.REJECTED;
                return new ItemExchangeResult(outcome, deductResult, null);
            }
        }

        ItemResult grantResult = itemService.grant(grantContext);
        if (!grantResult.isSuccess()) {
            // 扣减已经记账：不能当作整单失败。重试同一单号只会补发这一步。
            return new ItemExchangeResult(ItemExchangeResult.Outcome.DEDUCTED_ONLY, deductResult,
                    grantResult);
        }
        return new ItemExchangeResult(ItemExchangeResult.Outcome.COMPLETE, deductResult, grantResult);
    }

    /**
     * 发放侧的定义预检：<b>只查「能不能发」</b>，不查上限。
     *
     * <p>上限不在这里预判：那要把 {@link com.zyd.game.misc.item.ItemGrantPlanner} 的策略再算一遍，
     * 配置一改两处就会漂移，而漂移的表现是「预检说能发、实际发不出」——
     * 比不预检更糟。
     */
    private ItemResult checkGrantDefines(List<Item> items) {
        for (Item item : items) {
            ItemDefine define = catalog.define(item.type(), item.defineId()).orElse(null);
            if (define == null) {
                return ItemResult.DEFINE_NOT_EXIST;
            }
            if (!define.using()) {
                return ItemResult.DEFINE_DISABLED;
            }
        }
        return ItemResult.SUCCESS;
    }
}