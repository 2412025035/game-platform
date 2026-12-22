package com.zyd.game.gameserver.user.item;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;

import com.zyd.game.gameserver.peer.PeerMailDeliverOperation;
import com.zyd.game.misc.item.Item;
import com.zyd.game.misc.item.ItemCatalog;
import com.zyd.game.misc.item.ItemChangeReason;
import com.zyd.game.misc.item.ItemDefine;
import com.zyd.game.misc.item.ItemGrantPlan;
import com.zyd.game.misc.item.ItemGrantPlanner;
import com.zyd.game.misc.item.ItemResult;
import com.zyd.game.misc.item.ItemStorageMode;
import com.zyd.game.misc.item.ItemType;
import com.zyd.game.misc.mail.MailAttachment;
import com.zyd.game.misc.mail.MailDraft;
import com.zyd.game.misc.mail.MailType;
import com.zyd.game.misc.storage.snapshot.SnapshotStore;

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
 * 执行顺序：判重 → 投递溢出邮件 → 写余额 → 记流水 → 记命令记录。邮件排在余额之前，是因为
 * 它幂等（{@code (userId, sourceCommandId)} 唯一键判重）：先写余额再投递，一旦投递失败，
 * 重放时还没有命令记录，余额会被再加一遍。失败窗口是「余额已改、记录/流水缺失」，
 * 选它的理由见 {@code docs/reference/config-strategy.md} 与 {@code com.zyd.game.misc.storage} 的包说明。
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
 * <h2>上限与溢出策略（2026-12-11 接入运行期）</h2>
 * 上限判断不再写在本类里，而是交给 {@link ItemGrantPlanner}：它按定义声明的
 * {@link ItemDefine#overflow()} 算出「实发多少、溢出多少、去向哪里」，本类只负责按结果写入。
 * 能落地的策略是 {@code clamp}（截断后继续）、{@code convert}（折算后继续）与
 * {@code mail}（溢出部分投进邮箱，2026-12-11 接入）：<b>配置要求转邮件时，宁可不发，
 * 也不静默截断丢掉玩家的东西</b> —— 本进程没有邮箱时 {@code mail} 物品照旧不落地，
 * 因为「该发的没到账、邮箱里也没有」比整件不发更糟。{@code reject} 只跳过这一件。
 * 同一命令里其它物品照常发放，一件都没落地（也没有邮件投递）时才回 {@link ItemResult#EXCEED_LIMIT}。
 *
 * <p><b>溢出必留记录</b>（2026-12-11 裁决 4）：截断 / 拒收 / 折算余数都写进
 * {@code user_item_ledger}，<b>与物品形态无关</b> —— 只记形态 L 等于对最常截断的货币、
 * 道具没有记录。命令里本来就有审计物品时，溢出行与普通行按（类型, 定义 id）合并成同一行
 * （唯一键不允许一条命令对一项有两行）；一个审计物品都没有时走
 * {@link ItemAuditStore#recordOverflow}。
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

    /**
     * 溢出转邮件的投递口；{@code null} = 本进程没有邮箱（{@code mail} 策略的物品照旧不落地）。
     *
     * <p><b>为什么要一个取值器而不是直接持有服务</b>：邮箱在启动链后段才装（它依赖本服务），
     * 构造时还拿不到；用 {@code Supplier} 每次写时解析，就不会把「谁先初始化」变成隐性前置条件。
     */
    private final Supplier<Optional<PeerMailDeliverOperation.Delivery>> mailDelivery;

    /** 溢出转邮件的标题（玩家在邮箱列表里看到的就是它）。 */
    static final String MAIL_TITLE = "物品超上限转存";

    /** 溢出转邮件的正文：附件就是该发没发的部分，正文只解释来源。 */
    static final String MAIL_BODY = "你持有的该类物品已达上限，超出部分已转入邮箱，请及时领取。";

    /**
     * 溢出转邮件的发送人：不是人发的，但要能追到「是哪条写路径写的」
     * （与 {@code PeriodicPublisher.SYSTEM_OPERATOR} 同一写法）。
     */
    static final String MAIL_OPERATOR = "system:item-overflow";

    /** 不做判重的构造（用例 / 演算）；生产必须传命令记录。 */
    public UserItemService(ItemCatalog catalog, ItemStore store) {
        this(catalog, store, null, null, null);
    }

    /**
     * @param auditStore   审计流水；定义里出现 {@code LEDGER} 物品时必须非空
     * @param commandStore 命令记录（判重）；生产必须非空，否则重试会重复发放
     */
    public UserItemService(ItemCatalog catalog, ItemStore store, ItemAuditStore auditStore,
                           ItemCommandRecordStore commandStore) {
        this(catalog, store, auditStore, commandStore, null);
    }

    /**
     * @param mailDelivery 溢出转邮件的投递口取值器；{@code null} = 本进程没有邮箱
     */
    public UserItemService(ItemCatalog catalog, ItemStore store, ItemAuditStore auditStore,
                           ItemCommandRecordStore commandStore,
                           Supplier<Optional<PeerMailDeliverOperation.Delivery>> mailDelivery) {
        this.catalog = Objects.requireNonNull(catalog, "catalog");
        this.store = Objects.requireNonNull(store, "store");
        this.auditStore = auditStore;
        this.commandStore = commandStore;
        this.mailDelivery = mailDelivery;
    }

    /**
     * 发放。
     *
     * <p><b>超上限不等于失败</b>：上限判断交给 {@link ItemGrantPlanner}，按定义声明的
     * {@link ItemDefine#overflow()} 处理 —— {@code clamp} 截断后继续、{@code convert} 折算后继续、
     * {@code mail} 溢出部分投邮箱，都回 {@code SUCCESS}；{@code reject}（以及本进程没有邮箱时的
     * {@code mail}）只跳过这一件，同一命令里其它物品照常发放；
     * 一件都没发出去、也没有邮件投递时回 {@code EXCEED_LIMIT}。
     *
     * @return {@code SUCCESS} = 按策略写入（可能截断 / 折算，或这条命令之前已经成功过）；
     *         {@code EXCEED_LIMIT} = 一项都没写；其它 = 一项都没写
     */
    public ItemResult grant(ItemChangeContext context) {
        return grant(context, null);
    }

    /**
     * 带首次预览新鲜度守卫的发放。{@code guard=null} 只用于旧协议；重试时即使传入守卫，
     * 也必须由调用方把 {@link PreviewGuard#checkFreshness()} 设为 false。
     */
    public ItemResult grant(ItemChangeContext context, PreviewGuard guard) {
        Objects.requireNonNull(context, "context");
        ItemCommand original = originalCommand(context, true);
        ItemResult replayed = replayResult(original);
        if (replayed != null) {
            context.setReplayed();
            return replayed;
        }
        verifyFreshness(context, guard);
        Plan plan = plan(context, true, false);
        if (!plan.result().isSuccess()) {
            return plan.result();
        }
        ItemCommand command = fullCommand(context, plan, true);
        deliverOverflowMail(context, plan);
        store.applyDeltas(context.userId(), balanceDeltas(plan, true));
        recordAudit(context, plan, command);
        saveRecord(command, context.operator());
        context.setFinished();
        return ItemResult.SUCCESS;
    }

    /**
     * 扣减。
     *
     * @return {@code SUCCESS} = 全部扣成功（或这条命令之前已经成功过）；
     *         {@code NOT_ENOUGH} = 持有不足（生产快照仓储整批不写；兼容 ItemStore 的默认逐项
     *         实现可能已部分写入，见 {@link ItemStore#applyDeltas}）；其它 = 定义问题
     */
    public ItemResult reduce(ItemChangeContext context) {
        return reduce(context, null);
    }

    /**
     * 扣减，并允许调用方指定写入命令记录的载荷摘要。
     *
     * <p><b>仅用于同用户兑换的扣减侧</b>：普通扣减传 {@code null}，摘要仍只覆盖本条命令；
     * 兑换传入的整单摘要同时覆盖尚未执行的发放清单，保证 {@code :d} 成功后不能在重试时
     * 改换 {@code :g}。余额写入、审计流水与其他判重语义与 {@link #reduce(ItemChangeContext)}
     * 完全相同。
     */
    ItemResult reduce(ItemChangeContext context, String recordPayloadDigest) {
        Objects.requireNonNull(context, "context");
        ItemCommand original = originalCommand(context, false);
        String effectiveDigest = recordPayloadDigest == null
                ? ItemCommandDigests.digestOf(original) : recordPayloadDigest;
        ItemResult replayed = replayResult(original, effectiveDigest);
        if (replayed != null) {
            context.setReplayed();
            return replayed;
        }
        boolean allowOverdraft = ItemChangeReason.allowsOverdraft(context.reason());
        if (allowOverdraft && (context.operator() == null || context.operator().isBlank())) {
            // 负余额必须可解释：追缴/透支命令必须带操作员，且这里在任何写入之前拒绝。
            return ItemResult.PARAM_ERROR;
        }
        Plan plan = plan(context, false, allowOverdraft);
        if (!plan.result().isSuccess()) {
            return plan.result();
        }
        ItemCommand command = fullCommand(context, plan, false);
        // 生产快照仓储把整批增减合并为一次状态替换；兼容 ItemStore 仍可能逐项写。
        if (!store.applyDeltas(context.userId(), balanceDeltas(plan, false), allowOverdraft)) {
            context.setFinished();
            return ItemResult.NOT_ENOUGH;
        }
        recordAudit(context, plan, command);
        saveRecord(command, effectiveDigest, context.operator());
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
        Plan fromPlan = plan(fromContext, false,
                ItemChangeReason.allowsOverdraft(fromContext.reason()));
        if (!fromPlan.result().isSuccess()) {
            return fromPlan.result();
        }
        Plan toPlan = plan(toContext, true, false);
        if (!toPlan.result().isSuccess()) {
            return toPlan.result();
        }

        if (replayResult(fullCommand(fromContext, fromPlan, false)) == null) {
            if (!store.applyDeltas(fromUserId, balanceDeltas(fromPlan, false),
                    ItemChangeReason.allowsOverdraft(fromContext.reason()))) {
                fromContext.setFinished();
                toContext.setFinished();
                return ItemResult.NOT_ENOUGH;
            }
            recordAudit(fromContext, fromPlan, fullCommand(fromContext, fromPlan, false));
            saveRecord(fullCommand(fromContext, fromPlan, false), fromContext.operator());
        }
        if (replayResult(fullCommand(toContext, toPlan, true)) == null) {
            deliverOverflowMail(toContext, toPlan);
            store.applyDeltas(toUserId, balanceDeltas(toPlan, true));
            recordAudit(toContext, toPlan, fullCommand(toContext, toPlan, true));
            saveRecord(fullCommand(toContext, toPlan, true), toContext.operator());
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
     * <p><b>为什么同时留「应发」与「实发」两份</b>：{@code rowItems} / {@code deltas} 是按溢出策略
     * 处理后的实际写入量（{@code clamp} 会小于应发）；{@code requestedRowItems} /
     * {@code requestedDeltas} 是命令的<b>原始意图</b>，判重身份必须用它 —— 拿实际写入量算摘要，
     * 同一条命令重放时若余额不同就会算出不同摘要，被当成「换了载荷复用同一个 commandId」。
     *
     * @param result            校验结论；不成功时其它字段为空
     * @param rowItems          实际写入余额的物品（形态 R，已按策略处理）
     * @param deltas            实际写入余额的审计项（形态 L，已按策略处理）；发放为正、扣减为负
     * @param requestedRowItems 应发的余额项（判重身份用）
     * @param requestedDeltas   应发的审计项（判重身份用）
     * @param overflows         本次要留记录的溢出计划（含命令里没有审计物品的那些）
     * @param currents          与 {@code evaluations} 一一对应的发放前持有量（预览展示「当前余额」用）
     * @param overflowMail      溢出转邮件的那封；{@code null} = 没有要投递的部分
     * @param mailDrop          投递口；{@code null} = 本进程没有邮箱（此时不会有 {@code overflowMail}）
     */
    private record Plan(ItemResult result, List<Item> rowItems, List<ItemCommand.Delta> deltas,
                        List<Item> requestedRowItems, List<ItemCommand.Delta> requestedDeltas,
                        List<ItemGrantPlan> overflows, List<ItemGrantPlan> evaluations,
                        List<Long> currents,
                        MailDraft overflowMail, PeerMailDeliverOperation.Delivery mailDrop) {

        static Plan rejected(ItemResult result) {
            return new Plan(result, List.of(), List.of(), List.of(), List.of(), List.of(), List.of(),
                    List.of(), null, null);
        }

        boolean audited() {
            return !deltas.isEmpty();
        }
    }

    /** 校验整批，并决定哪些项要记审计、每项实发多少（溢出策略在这里生效）。 */
    private Plan plan(ItemChangeContext context, boolean grant) {
        return plan(context, grant, false);
    }

    /**
     * @param allowOverdraft 扣减时是否允许把余额扣成负数（<b>只有追缴 / 追扣</b>为 true，
     *                       见 {@code ItemChangeReason#allowsOverdraft}）
     */
    private Plan plan(ItemChangeContext context, boolean grant, boolean allowOverdraft) {
        context.checkBeforeValidate();
        Map<ItemType, Map<Integer, Long>> holdings = new HashMap<>();
        List<Item> rowItems = new ArrayList<>();
        List<ItemCommand.Delta> deltas = new ArrayList<>();
        List<Item> requestedRowItems = new ArrayList<>();
        List<ItemCommand.Delta> requestedDeltas = new ArrayList<>();
        List<ItemGrantPlan> overflows = new ArrayList<>();
        List<ItemGrantPlan> evaluations = new ArrayList<>();
        List<Long> currents = new ArrayList<>();
        ItemResult result = ItemResult.SUCCESS;
        long applied = 0L;
        // 溢出转邮件的投递口：**每次校验时解析**（邮箱在启动链后段才装，缓存住就把「谁先初始化」
        // 变成隐性前置条件）。邮件领取（{@code MAIL_CLAIM}）不再转邮件：那只是把附件在邮箱里
        // 挪来挪去（旧邮件被领走、新邮件多一封），玩家看到的东西一个没变；附件留在原邮件里、
        // 等上限腾出来再领才是预期。
        PeerMailDeliverOperation.Delivery mailDrop =
                grant && !ItemChangeReason.MAIL_CLAIM.equals(context.reason()) ? resolveMailDrop() : null;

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
            boolean ledger = define.storage() == ItemStorageMode.LEDGER;
            if (ledger) {
                requireAuditStore();
                // 有审计的物品必须有判重：没有命令记录就没有「重试不重复发放」的依据。
                requireCommandStore();
                requestedDeltas.add(new ItemCommand.Delta(item.type(), item.defineId(),
                        grant ? item.amount() : -item.amount()));
            } else {
                requestedRowItems.add(item);
            }

            // 余额权威：上限、溢出、「够不够」都读余额表。
            if (!grant) {
                // 追缴允许透支（欠款语义）：仍要算出实扣量并更新持有量缓存，只是不因不足而中止。
                if (currentOf(context.userId(), item, holdings) < item.amount() && !allowOverdraft) {
                    result = ItemResult.NOT_ENOUGH;
                    break;
                }
                applied += recordApplied(item.type(), item.defineId(), -item.amount(), ledger,
                        rowItems, deltas, holdings);
                continue;
            }
            // 不限上限的物品不读余额表（读它只为算上限，这里没有上限可算）：持有量按 0 传，
            // 纯函数对「不限上限」的定义本来也用不到它。
            long current = define.limited() ? currentOf(context.userId(), item, holdings) : 0L;
            // 纯函数算「实发 / 溢出 / 去向」，本类只按结果写 —— 发放点不再各写一套上限判断。
            ItemGrantPlan grantPlan = ItemGrantPlanner.plan(define, current, item.amount());
            evaluations.add(grantPlan);
            currents.add(current);
            if (!landable(grantPlan, mailDrop)) {
                // 这一件不落地，但**不让同一命令里的其它物品跟着失败**（§4.2 约束 2：
                // 整单失败是最差的结果 —— 玩家做完任务什么都没拿到，客服还得手工补）。
                // 一件都没落地时下面统一回 EXCEED_LIMIT。
                //
                // 拒收要留记录（它是终局结论：「这一件不受理」）；转邮件不落地时**不记录** ——
                // 记成 policy=mail 等于宣称已经送进邮箱，那是假账。
                if (grantPlan.rejected()) {
                    overflows.add(grantPlan);
                }
                continue;
            }
            if (grantPlan.hasOverflow()) {
                // 截断 / 折算余数 / 转邮件：该发没发的部分必须有行，否则「应发 100 只到账 20」无从解释。
                // 转邮件的那部分确实进了邮箱（写余额之前就投递），所以记 policy=mail 是真账。
                overflows.add(grantPlan);
            }
            applied += recordApplied(grantPlan.type(), grantPlan.defineId(), grantPlan.granted(),
                    ledger, rowItems, deltas, holdings);
            if (grantPlan.converted() != null) {
                applied += recordConverted(context, grantPlan.converted(), rowItems, deltas, holdings,
                        overflows, mailDrop);
            }
        }

        if (!result.isSuccess()) {
            return Plan.rejected(result);
        }
        long mailed = 0L;
        for (ItemGrantPlan plan : overflows) {
            mailed = Math.addExact(mailed, plan.mailed());
        }
        if (grant && applied == 0L && mailed == 0L) {
            // 一件都没发出去（整笔拒收，或上限已满、处理之后实发是 0）：回 EXCEED_LIMIT
            // 而不是「成功但什么都没发」—— 邮件领取靠它把附件留在箱子里「稍后再领」。
            // 转邮件的不算「没发」：东西进了邮箱，玩家看得到、也领得到。
            return Plan.rejected(ItemResult.EXCEED_LIMIT);
        }
        context.setValidated();
        // 没有投递口就没有邮件：此时溢出计划里不该有「已投递」的部分（下面按 landable 已挡过，
        // 折算目标那一层见 {@link #recordConverted}）。
        MailDraft overflowMail = mailDrop == null ? null : overflowMail(context, overflows);
        return new Plan(ItemResult.SUCCESS, rowItems, deltas, requestedRowItems, requestedDeltas,
                overflows, evaluations, currents, overflowMail, mailDrop);
    }

    /**
     * 只读预览：复用真实发放的 plan，但不投递溢出邮件、不改余额、不写审计或命令记录。
     * 返回的 context 已结束，调用方不得再拿它执行。
     */
    Preview inspectGrant(ItemChangeContext context) {
        Plan plan = plan(context, true, false);
        context.setPreviewed();
        return new Preview(plan.result(), plan.evaluations(), plan.currents());
    }

    /** 预览内部结果；{@code currents} 与 {@code plans} 一一对应。调用方负责在用户串行上下文中使用。 */
    record Preview(ItemResult result, List<ItemGrantPlan> plans, List<Long> currents) {
    }

    private void verifyFreshness(ItemChangeContext context, PreviewGuard guard) {
        if (guard == null || !guard.checkFreshness()) {
            return;
        }
        if (!(store instanceof SnapshotItemStore snapshotStore)) {
            throw new ItemPreviewStaleException("当前物品仓储不支持缓存修订预览，请重新预览");
        }
        SnapshotStore.VersionedValue<ItemSnapshot> versioned =
                snapshotStore.snapshots().getVersioned(context.userId());
        String currentInstance = ItemRuntimeIds.cacheInstanceId(snapshotStore);
        if (!Objects.equals(guard.cacheInstanceId(), currentInstance)
                || guard.cacheRevision() != versioned.version()) {
            throw new ItemPreviewStaleException("预览后用户 " + context.userId()
                    + " 的库存已变化（预览 revision=" + guard.cacheRevision() + "，当前 revision="
                    + versioned.version() + "）；本次未执行，请重新预览");
        }
        String currentDefinitions = definitionDigest(context);
        if (!Objects.equals(guard.definitionDigest(), currentDefinitions)) {
            throw new ItemPreviewStaleException("预览后相关物品定义已变化；本次未执行，请重新预览");
        }
    }

    /** 当前请求涉及定义的稳定摘要；查询失败按部署故障抛出，不能当成“定义没变”。 */
    String definitionDigest(ItemChangeContext context) {
        return ItemDefinitionDigest.of(catalog, context.mergedItems());
    }

    /** 预览回复里的缓存实例标识；非快照仓储没有实例概念，回空。 */
    String cacheInstanceId() {
        return store instanceof SnapshotItemStore snapshotStore
                ? ItemRuntimeIds.cacheInstanceId(snapshotStore) : "";
    }

    /** 预览回复里的缓存修订；非快照仓储回 0。 */
    long cacheRevision(long userId) {
        return store instanceof SnapshotItemStore snapshotStore
                ? snapshotStore.snapshots().getVersioned(userId).version() : 0L;
    }

    /**
     * 这次算出来的结果，能不能在本写路径上落地。
     *
     * <p>{@code clamp} / {@code convert} 在纯计算里已经算完，照着写就行；{@code reject} 的语义
     * 就是「这一件不受理」；{@code mail} 需要投递口 —— 有投递口就落地（溢出部分进邮箱），
     * 没有投递口就不落地：<b>配置要求转邮件时，宁可不发也不静默截断</b>，
     * 否则玩家看到的是「该发的没到账，邮箱里也没有」。
     *
     * <p><b>没有溢出要投递的 {@code mail} 物品照常发放</b>：只有真的溢出、需要往邮箱送的那部分
     * 没有去处时，这一件才不落地 —— 否则「勾了超限发邮件」的普通物品会永远发不出去。
     *
     * <p><b>不落地只影响这一件</b>：调用方按「跳过」处理，同一命令里其它物品照常发放。
     */
    private static boolean landable(ItemGrantPlan plan, PeerMailDeliverOperation.Delivery mailDrop) {
        if (plan.rejected()) {
            return false;
        }
        return plan.mailed() == 0L || mailDrop != null;
    }

    /**
     * 把「该发没发、按定义策略转邮件」的那部分投进邮箱。
     *
     * <p><b>为什么先投递、后写余额</b>：投递按 {@code (userId, sourceCommandId)} 唯一键判重，
     * 重放只会命中同一封（{@code sourceCommandId} 就是本命令的 {@code changeSetId}）；
     * 反过来（先写余额、后投递）一旦投递失败，重放时还没有命令记录，余额会被再加一遍。
     *
     * <p><b>失败不吞</b>：投递抛异常时余额还没写，调用方看到的是「结果未知」，
     * 按原 {@code commandId} 重试即可（判重会闭合）—— 折成「成功但邮件没发」会丢东西。
     */
    private static void deliverOverflowMail(ItemChangeContext context, Plan plan) {
        if (plan.overflowMail() == null) {
            return;
        }
        plan.mailDrop().deliver(context.changeSetId(), plan.overflowMail());
    }

    /**
     * 把溢出计划里「转邮件」的部分拼成一封邮件（一项一个附件）。
     *
     * <p><b>一条命令最多一封</b>：唯一键是 {@code (userId, sourceCommandId)}，同一命令投两封
     * 会有一封被当成重复丢掉；拼成一封也正好对上「这笔发放的东西都在这里」。
     *
     * @return {@code null} = 没有要投递的部分
     */
    private static MailDraft overflowMail(ItemChangeContext context, List<ItemGrantPlan> overflows) {
        List<MailAttachment> attachments = new ArrayList<>();
        for (ItemGrantPlan plan : overflows) {
            if (plan.mailed() > 0L) {
                attachments.add(new MailAttachment(plan.type().storageName(), plan.defineId(),
                        plan.mailed()));
            }
        }
        if (attachments.isEmpty()) {
            return null;
        }
        // 类型选补偿：它允许撤回（超上限转存配错时能收回），且有效期最长（30 天）。
        MailType type = MailType.COMPENSATION;
        long nowMs = System.currentTimeMillis();
        return new MailDraft(context.userId(), type, MAIL_TITLE, MAIL_BODY, attachments,
                MAIL_OPERATOR, context.reason(), nowMs, nowMs + type.defaultExpiryMs());
    }

    /** 溢出转邮件的投递口；{@code null} = 本进程没有邮箱。 */
    private PeerMailDeliverOperation.Delivery resolveMailDrop() {
        return mailDelivery == null ? null : mailDelivery.get().orElse(null);
    }

    /**
     * 记一项实际写入（发放为正、扣减为负），并把持有量缓存更新到「写完之后」。
     *
     * <p>数量为 0 时什么都不记：截断后实发 0 的物品不该在余额表里留下一行 0。
     *
     * <p><b>只更新已经整表读过的类型</b>：缓存里没有这一类型，说明这条命令没读过它
     * （不限上限的物品不读余额表）。这时把「只有本命令增量」的半张表塞进去，后面同类型的
     * 上限判断就会拿它当持有量 —— 少算了库里的存量，凭空多发出东西。
     *
     * @return 实际计入持有量的数量（非负）
     */
    private static long recordApplied(ItemType type, int defineId, long signedDelta, boolean ledger,
                                      List<Item> rowItems, List<ItemCommand.Delta> deltas,
                                      Map<ItemType, Map<Integer, Long>> holdings) {
        if (signedDelta == 0L) {
            return 0L;
        }
        long amount = Math.abs(signedDelta);
        if (ledger) {
            deltas.add(new ItemCommand.Delta(type, defineId, signedDelta));
        } else {
            rowItems.add(Item.of(type, defineId, amount));
        }
        Map<Integer, Long> byId = holdings.get(type);
        if (byId != null) {
            byId.merge(defineId, signedDelta, Long::sum);
        }
        return amount;
    }

    /**
     * 记一项折算得到的物品：按<b>目标自己</b>的定义再算一次上限（只算这一层，不再二次折算）。
     *
     * <p><b>为什么不再递归</b>：折算目标自己也溢出时继续折算，配置成环（A→B→A）就会无限展开。
     * 所以第二层一律按截断处理 —— 目标声明的 {@code convert} 在这一层不生效；
     * 目标声明 {@code mail} 时也只在有投递口时才算数（没邮箱就当截断，理由同上）。
     *
     * @return 实际计入持有量的数量
     * @throws IllegalStateException 折算目标在目录里查不到或已停用（配置错误，不能静默吞掉）
     */
    private long recordConverted(ItemChangeContext context, Item converted,
                                 List<Item> rowItems, List<ItemCommand.Delta> deltas,
                                 Map<ItemType, Map<Integer, Long>> holdings,
                                 List<ItemGrantPlan> overflows,
                                 PeerMailDeliverOperation.Delivery mailDrop) {
        ItemDefine target = catalog.define(converted.type(), converted.defineId()).orElse(null);
        if (target == null || !target.using()) {
            // 折算结果无处可去：静默丢掉等于把玩家的东西吃掉，所以直接报配置错误。
            throw new IllegalStateException("物品 " + converted.summary() + " 的折算目标在定义目录里"
                    + "查不到或已停用：convert 的 target 必须是一个可发放的定义（type="
                    + converted.type().storageName() + ", id=" + converted.defineId() + "）");
        }
        boolean ledger = target.storage() == ItemStorageMode.LEDGER;
        if (ledger) {
            requireAuditStore();
            requireCommandStore();
        }
        // 目标同样不限上限时不读余额表（与发放同一条理由）。
        long current = target.limited() ? currentOf(context.userId(), converted, holdings) : 0L;
        ItemGrantPlan targetPlan = ItemGrantPlanner.plan(target, current, converted.amount());
        if (targetPlan.hasOverflow() && (targetPlan.mailed() == 0L || mailDrop != null)) {
            // 第二层被截断（或折算目标自己配了拒收）：折算出来的东西也没全到手，同样要留记录。
            // 目标配了转邮件而本进程没有邮箱时不记录 —— 东西没进邮箱，记 policy=mail 是假账
            // （这一层按截断处理，与「第二层不再二次折算」同一条判据）。
            overflows.add(targetPlan);
        }
        return recordApplied(targetPlan.type(), targetPlan.defineId(), targetPlan.granted(),
                ledger, rowItems, deltas, holdings);
    }

    /**
     * 读当前持有（余额表，权威）；同一条命令里同类型只读一次。
     *
     * <p><b>为什么要复制一份</b>：缓存会被「已算进去但还没落库」的增量更新（同一批里后面的物品
     * 要按更新后的持有量算上限），而 {@link ItemStore#read} 不保证返回副本 ——
     * 直接往它返回的表里 merge，等于把没落库的增量塞进存储。
     */
    private long currentOf(long userId, Item item, Map<ItemType, Map<Integer, Long>> cache) {
        Map<Integer, Long> byId = cache.computeIfAbsent(item.type(),
                type -> new HashMap<>(store.read(userId, type)));
        return byId.getOrDefault(item.defineId(), 0L);
    }

    /** 审计流水用的命令：<b>只含审计物品</b>（流水里不该出现没声明审计的物品）。 */
    private static ItemCommand auditedCommand(ItemChangeContext context, Plan plan) {
        return new ItemCommand(context.changeSetId(), context.userId(), context.reason(), plan.deltas());
    }

    /**
     * 记审计：<b>溢出必须留记录，与物品形态无关</b>（2026-12-11 裁决 4）。
     *
     * <ul>
     *   <li>命令里有审计物品 → 照旧记它们的流水，并把溢出计划一并带上（溢出行与普通行按
     *       （类型, 定义 id）合并成同一行，唯一键不允许一条命令对一项有两行）；</li>
     *   <li>命令里一个审计物品都没有 → 只记溢出。这时构造不出 {@link ItemCommand}（它要求至少
     *       一个非零增量，而溢出物品可能一件都没落地），所以走另一个入口，载荷摘要与命令记录同口径。</li>
     * </ul>
     *
     * <p><b>本进程没有装配流水时跳过</b>：用例与演算没有 {@code user_item_ledger}，
     * 那里也没有「该发没到账」的玩家要解释。
     */
    private void recordAudit(ItemChangeContext context, Plan plan, ItemCommand command) {
        if (plan.audited()) {
            requireAuditStore().record(auditedCommand(context, plan), plan.overflows());
            return;
        }
        if (plan.overflows().isEmpty() || auditStore == null) {
            return;
        }
        auditStore.recordOverflow(context.changeSetId(), context.userId(),
                ItemCommandDigests.digestOf(command), context.reason(), plan.overflows());
    }

    /**
     * 把执行计划转换成余额仓储的一次批量增量：形态 R 的行物品与形态 L 的审计物品合在一起，
     * 保留正负方向。相同 (类型, 定义 id) 先合并，避免批量实现收到重复键。
     */
    private static Map<ItemType, Map<Integer, Long>> balanceDeltas(Plan plan, boolean grant) {
        Map<ItemType, Map<Integer, Long>> result = new LinkedHashMap<>();
        for (Item item : plan.rowItems()) {
            long signed = grant ? item.amount() : Math.negateExact(item.amount());
            result.computeIfAbsent(item.type(), ignored -> new LinkedHashMap<>())
                    .merge(item.defineId(), signed, Math::addExact);
        }
        for (ItemCommand.Delta delta : plan.deltas()) {
            result.computeIfAbsent(delta.type(), ignored -> new LinkedHashMap<>())
                    .merge(delta.defineId(), delta.delta(), Math::addExact);
        }
        return result;
    }

    /**
     * 不依赖定义与当前余额的原始命令：供执行前判重。
     *
     * <p>{@link #fullCommand} 里的 requested 清单来自 plan；而 plan 会先查定义。
     * 已成功命令的重试必须在「定义已下架 / 当前余额不足 / 上限已变化」时仍能返回原结果，
     * 所以这里直接使用 context 的规范化原始物品。两种方法算出的普通命令摘要必须完全一致。
     */
    private static ItemCommand originalCommand(ItemChangeContext context, boolean grant) {
        List<ItemCommand.Delta> deltas = new ArrayList<>(context.mergedItems().size());
        for (Item item : context.mergedItems()) {
            deltas.add(new ItemCommand.Delta(item.type(), item.defineId(),
                    grant ? item.amount() : Math.negateExact(item.amount())));
        }
        return new ItemCommand(context.changeSetId(), context.userId(), context.reason(), deltas);
    }

    /**
     * 判重用的命令：<b>覆盖整条命令的原始意图</b>（含形态 R 的物品），按方向补符号。
     *
     * <p><b>用「应发」而不是「实发」算身份</b>：命令身份描述的是「这次要做什么」，不是结果。
     * 拿实发算摘要，同一条命令重放时若余额变了就会算出不同摘要，被判成
     * 「换了载荷复用同一个 commandId」而抛冲突 —— 那时玩家的东西已经发过了。
     */
    private static ItemCommand fullCommand(ItemChangeContext context, Plan plan, boolean grant) {
        List<ItemCommand.Delta> deltas = new ArrayList<>(
                plan.requestedDeltas().size() + plan.requestedRowItems().size());
        deltas.addAll(plan.requestedDeltas());
        for (Item item : plan.requestedRowItems()) {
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
        return replayResult(command, ItemCommandDigests.digestOf(command));
    }

    /** @param expectedDigest 本次意图应匹配的记录摘要；兑换扣减侧传整单摘要。 */
    private ItemResult replayResult(ItemCommand command, String expectedDigest) {
        if (commandStore == null) {
            return null;
        }
        Optional<ItemCommandRecordStore.Record> existing =
                commandStore.find(command.userId(), command.commandId());
        if (existing.isEmpty()) {
            return null;
        }
        ItemCommandRecordStore.Record record = existing.get();
        if (!expectedDigest.equals(record.payloadDigest())) {
            throw new ItemCommandConflictException(command.commandId(),
                    "同一个 commandId「" + command.commandId() + "」的载荷与已执行的那次不同："
                            + "已执行=" + record.payloadDigest() + "，本次=" + expectedDigest
                            + "。命令身份不能被复用 —— 换一个 commandId 重新提交");
        }
        try {
            return ItemResult.valueOf(record.result());
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("命令记录「" + command.commandId() + "」里的结论「"
                    + record.result() + "」本版本不认识（记录由更新版本写入？）", e);
        }
    }

    private void saveRecord(ItemCommand command, String operator) {
        saveRecord(command, ItemCommandDigests.digestOf(command), operator);
    }

    private void saveRecord(ItemCommand command, String payloadDigest, String operator) {
        if (commandStore == null) {
            return;
        }
        commandStore.save(new ItemCommandRecordStore.Record(command.commandId(), command.userId(),
                payloadDigest, ItemResult.SUCCESS.name(), System.currentTimeMillis(),
                operator, command.reason()));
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
