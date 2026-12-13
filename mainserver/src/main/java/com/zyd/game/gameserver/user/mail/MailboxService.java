package com.zyd.game.gameserver.user.mail;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.LongSupplier;

import com.zyd.game.gameserver.user.item.ItemChangeContext;
import com.zyd.game.gameserver.user.item.UserItemService;
import com.zyd.game.misc.item.Item;
import com.zyd.game.misc.item.ItemChangeReason;
import com.zyd.game.misc.item.ItemResult;
import com.zyd.game.misc.item.ItemType;
import com.zyd.game.misc.mail.Mail;
import com.zyd.game.misc.mail.MailAttachment;
import com.zyd.game.misc.mail.MailDraft;
import com.zyd.game.misc.mail.MailboxStore;
import com.zyd.game.misc.storage.DurabilityBarrier;

/**
 * <b>游戏服侧的邮箱</b>：玩家读邮件、标已读、领取附件。
 *
 * <h2>领取顺序：<b>先发物品、刷盘，再标记已领取</b>（与直觉相反，是有意的）</h2>
 * 两种顺序各有一个崩溃窗口，必须挑「丢了能自愈」的那个：
 * <ul>
 *   <li><b>先标记后发放</b>：标记成功、发放前崩溃 → 邮件显示「已领取」，物品从未到账。
 *       玩家看不到、GM 也看不出来（库里状态是「正常」），只能人工补偿 —— <b>不可自愈</b>；</li>
 *   <li><b>先发放后标记</b>：发放成功、标记前崩溃 → 邮件仍是「未领取」，玩家再点一次。
 *       这时 {@code user_item_command} 里已有 {@code mail:<userId>:<mailId>} 这一条，
 *       发放按命令身份判重直接返回原结果、<b>不会再加一次</b>，然后才标记。
 *       代价只是「多发了一次判重查询」，结果是<b>自愈</b>。</li>
 * </ul>
 * 所以本类是「先 grant、<b>刷盘</b>、后 store.claim」。中间的刷盘是 2026-12-03 加上的：
 * 余额改为快照模式后，grant 只改缓存，不刷盘就标「已领」会让崩溃窗口变成
 * 「邮件已领、物品在内存里丢了」—— 没有任何记录可以重放。
 * 判重不在本类里做 —— 它由 {@link UserItemService#grant} 的 {@code changeSetId} 保证
 * （命令身份 = {@code mail:<userId>:<mailId>}，只由 {@code MailId} 决定，重试永不变）。
 *
 * <h2>并发领取</h2>
 * 同一封邮件被 8 个请求同时领：8 个都通过「可领」检查，8 个都用同一个命令身份发放 ——
 * 第一个真加物品，其余 7 个拿到判重重放。结果与设计文档 §8 的判据一致：
 * <b>物品只加一次，8 次都返回成功</b>。
 * 换句话说：<b>「只会成功一次」靠的是命令判重，不是邮件表上的条件 UPDATE</b>；
 * 邮件表那边的条件 UPDATE 只用于「撤回与领取互斥」。
 *
 * <h2>与 GM 直发的区别</h2>
 * GM 直发（{@code user.item.grant}）是 GM 直接改库存；本类只处理「玩家自己领」。
 * 两条路径都经过 {@link UserItemService}，所以「谁在什么时候动了资产」口径一致。
 *
 * <p><b>并发</b>：本类无可变状态；串行化由上层（用户 Actor）与
 * {@link UserItemService} 的命令判重共同保证。
 */
public final class MailboxService {

    /** 一次列出的默认条数（比邮箱上限 500 小得多：一次拉太多没有意义）。 */
    public static final int DEFAULT_PAGE_SIZE = 50;

    /** 领取的结果分类。 */
    public enum ClaimOutcome {
        /** 本次（或此前的某次）领取已完成，物品已在账上且<b>余额已落库</b>。 */
        CLAIMED,
        /** 已过期 / 已撤回 / 已领取 —— 界面应提示「邮件已失效」。 */
        NOT_CLAIMABLE,
        /** 没有这封邮件，或不属于这个用户（不区分，避免探测别人的邮件 id）。 */
        NOT_FOUND,
        /** 发放被业务规则拒绝（例如超出持有上限）。物品没加，邮件保持未领取。 */
        GRANT_REJECTED
    }

    /**
     * 领取结果。
     *
     * @param outcome    分类
     * @param itemResult 发放结论（{@link ClaimOutcome#GRANT_REJECTED} 时非空，便于界面显示原因）
     * @param granted    本次调用发放成功的附件（界面用来弹「获得了 X」）；
     *                   无附件邮件、重放、拒绝时为空。并发重复领取同一封邮件时每一方都可能拿到
     *                   这份列表，但物品只加一次（命令身份判重）—— 它只用于提示，不是对账依据
     */
    public record ClaimResult(ClaimOutcome outcome, ItemResult itemResult, List<MailAttachment> granted) {

        public ClaimResult {
            granted = granted == null ? List.of() : List.copyOf(granted);
        }

        static ClaimResult of(ClaimOutcome outcome) {
            return new ClaimResult(outcome, null, List.of());
        }

        static ClaimResult claimed(List<MailAttachment> granted) {
            return new ClaimResult(ClaimOutcome.CLAIMED, null, granted);
        }
    }

    /**
     * 把一次领取放进<b>该用户的串行上下文</b>里跑。
     *
     * <p><b>为什么领取要额外投一次</b>：引擎把入站命令分发到<b>会话 lane</b>
     * （{@code MessageAsynHandler#handleRequest} → {@code SessionRequestLane}），
     * 而 GM 直发走的是<b>用户 Actor</b>（{@code UserItemWriteGate}：在线投 Actor、离线按 userId 分片加锁）。
     * 「会话串行 ≠ 用户串行」—— 两者是两个执行点，同时改同一个用户的余额就会破上限或让命令记录重复。
     * 所以玩家领取必须经同一个闸门，和 GM 直发排队。
     *
     * <p>生产实现在「Actor 可用」时投给 Actor 并等结果；不可用时<b>就地执行</b>
     * （闸门的回落本来就是这条会话 lane，就地跑与回落是同一个执行点，只是不自我阻塞）。
     *
     * <p><b>为什么方法签名没有泛型</b>：Java 的 lambda 不能实现「接口里的泛型方法」，
     * 只能是接口本身带类型参数或用具体类型。这里只有一种动作（领取），所以直接用具体类型。
     *
     * <p><b>超时语义</b>：投出去的工作可能已执行完 —— 抛
     * {@link com.zyd.game.gameserver.user.item.ItemWriteUnknownException}，
     * 调用方要按原命令身份（{@code mail:<userId>:<mailId>}）重试，不能换新身份。
     */
    public interface SerialRunner {

        /**
         * @param userId 用户
         * @param work   要在这个用户的串行上下文里执行的动作
         * @return 动作的返回值
         */
        ClaimResult call(long userId, java.util.function.Supplier<ClaimResult> work);
    }

    /**
     * 生产闸门：在线投用户 Actor 并等结果，Actor 不可用时就地执行。
     *
     * <p>见 {@link SerialRunner} 的说明：从会话 lane 内部往同一 lane 投递并等待会自我阻塞，
     * 所以这里先用 {@code UserSerialDispatch.actorAvailable()} 分辨两种情况。
     */
    /** 组合根与广播领取共用同一套用户串行化语义。 */
    public static SerialRunner defaultSerialRunnerForExtension() {
        return defaultSerialRunner();
    }

    static SerialRunner defaultSerialRunner() {
        return (userId, work) -> com.zyd.game.gameserver.user.UserSerialDispatch.actorAvailable()
                ? com.zyd.game.gameserver.user.item.UserItemWriteGate.DEFAULT.call(userId, work::get)
                : work.get();
    }

    private final MailboxStore store;
    private final UserItemService itemService;
    private final LongSupplier clockMs;
    private final SerialRunner serialRunner;
    private final DurabilityBarrier<Long> durabilityBarrier;

    /**
     * 生产构造：系统时钟 + 生产闸门。
     *
     * @param durabilityBarrier 把该用户余额快照刷进库的入口（组合根传
     *                          {@code itemSnapshotStore::flushOwner}）；<b>不能省</b> ——
     *                          少了它，「先发物品再标已领」的顺序就不再成立
     */
    public MailboxService(MailboxStore store, UserItemService itemService,
                          DurabilityBarrier<Long> durabilityBarrier) {
        this(store, itemService, System::currentTimeMillis, defaultSerialRunner(), durabilityBarrier);
    }

    /** 用例入口：连闸门一起注入，用来钉住「领取确实经该用户的串行上下文」。 */
    MailboxService(MailboxStore store, UserItemService itemService, LongSupplier clockMs,
                   SerialRunner serialRunner, DurabilityBarrier<Long> durabilityBarrier) {
        this.store = Objects.requireNonNull(store, "store 不能为 null");
        this.itemService = Objects.requireNonNull(itemService, "itemService 不能为 null");
        this.clockMs = Objects.requireNonNull(clockMs, "clockMs 不能为 null");
        this.serialRunner = Objects.requireNonNull(serialRunner, "serialRunner 不能为 null");
        this.durabilityBarrier = Objects.requireNonNull(durabilityBarrier,
                "durabilityBarrier 不能为 null：没有它就无法保证「物品已落库」再标已领");
    }


    /**
     * 玩家可见的邮件（未撤回、未过期；已领取的仍显示）。
     *
     * @param userId 玩家
     * @param limit  最多几封（{@code <=0} 用默认值）
     */
    public List<Mail> inbox(long userId, int limit) {
        return store.listVisible(userId, clockMs.getAsLong(), limit <= 0 ? DEFAULT_PAGE_SIZE : limit);
    }

    /**
     * 未领取的封数（界面的红点）。
     *
     * <p><b>为什么不从 {@link #inbox} 的结果里数</b>：列表会被 {@code limit} 截断，
     * 而红点要的是全量；两者混用会出现「列表只拉了 50 封，红点也跟着变成 50」。
     *
     * @param userId 玩家
     */
    public int unclaimedCount(long userId) {
        return store.countUnclaimed(userId, clockMs.getAsLong());
    }

    /**
     * 当前时刻（本服务用的那个时钟，epoch 毫秒）。
     *
     * <p>给「把邮件翻成下行消息」的那一层用：{@code claimable} 之类的判定必须与
     * 「能不能领」用<b>同一个时钟</b>，否则用例注入假时钟时会得到自相矛盾的响应
     * （状态说不可领、列表说可领）。
     */
    public long nowMs() {
        return clockMs.getAsLong();
    }

    /**
     * <b>幂等投递</b>：写一封邮件，按 {@code (userId, sourceCommandId)} 去重。
     *
     * <p><b>定位</b>：跨服 / 外部奖励的默认通道（设计 §7.2 通道 A）。领取仍走
     * {@link #claim}（先发物品、再标已领取），所以这里只负责「信送到」。
     *
     * <p><b>为什么要传 {@code sourceCommandId}</b>：投递方可能在「已写入但应答丢失」后重试。
     * 用确定性键（{@code CrossCommandIds.of(...)}）由数据库唯一键判重，比内存去重可靠
     * （内存记录在重启后消失，而重试恰恰常发生在重启之后）。
     *
     * @return 新邮件的 {@code MailId}；已投递过时返回空（幂等命中，不是错误）
     */
    public Optional<Long> deliver(String sourceCommandId, MailDraft draft) {
        Objects.requireNonNull(draft, "draft");
        if (sourceCommandId == null || sourceCommandId.isBlank()) {
            throw new IllegalArgumentException("sourceCommandId 不能为空：幂等投递必须能判重");
        }
        return store.deliverIfAbsent(sourceCommandId, draft);
    }

    /**
     * 标记已读（幂等；已读的不改首次时间）。
     *
     * @return {@code false} = 没有这封邮件 / 不属于该用户 / 已撤回
     */
    public boolean markRead(long userId, long mailId) {
        return store.markRead(mailId, userId, clockMs.getAsLong());
    }

    /**
     * 领取附件。
     *
     * <p>顺序见类注释：<b>先 grant、后标记</b>。
     *
     * <p><b>整个动作在该用户的串行上下文里执行</b>（见 {@link SerialRunner}）：领取会改余额，
     * 而 GM 直发走的是用户 Actor，两个执行点并发改同一用户就会破上限。
     *
     * @param userId 玩家
     * @param mailId 邮件
     * @return 结论；{@link ClaimOutcome#CLAIMED} 表示物品已在账上（可能是本次，也可能是此前的重放）
     * @throws com.zyd.game.gameserver.user.item.ItemWriteUnknownException 结果未知
     *         （等用户 Actor / 等锁超时）—— <b>可能已经发放</b>，按原命令身份重试，不要换新身份
     */
    public ClaimResult claim(long userId, long mailId) {
        return serialRunner.call(userId, () -> claimInSerialContext(userId, mailId));
    }

    /**
     * 领取的实现体（调用方必须已经在<b>该用户的串行上下文</b>里）。
     *
     * <p>包内可见是为了让用例能单独测「两次领取之间没有加锁」这件事；
     * 业务代码一律走 {@link #claim(long, long)}。
     */
    ClaimResult claimInSerialContext(long userId, long mailId) {
        long nowMs = clockMs.getAsLong();
        // 带 userId 查：邮件按收件人分片，没有 userId 就只能扫全部库
        Optional<Mail> found = store.find(userId, mailId);
        if (found.isEmpty()) {
            // 不区分「不存在」与「别人的」：区分了就能被用来探测别人的邮件 id。
            return ClaimResult.of(ClaimOutcome.NOT_FOUND);
        }
        Mail mail = found.get();
        if (!mail.claimableAt(nowMs)) {
            // 已领 / 已撤回 / 已过期。界面应把「已领」与「失效」分开显示（用 claimed() 判断）——
            // 三种情况不要翻译成同一句提示，否则玩家会以为自己的东西没了。
            return ClaimResult.of(ClaimOutcome.NOT_CLAIMABLE);
        }
        if (mail.attachments().isEmpty()) {
            // 无附件的邮件（只有 SYSTEM 允许）：领取 = 标上状态，没有物品可加。
            store.claim(mail, nowMs);
            return ClaimResult.claimed(List.of());
        }

        ItemResult result = itemService.grant(ItemChangeContext.of(userId,
                ItemChangeReason.MAIL_CLAIM, mail.claimCommandId(), toItems(mail.attachments())));
        if (!result.isSuccess()) {
            // 业务拒绝（例如超出上限）：物品没加，邮件保持未领取，玩家可以稍后再领。
            return new ClaimResult(ClaimOutcome.GRANT_REJECTED, result, List.of());
        }
        // 跨模式提交：余额是快照（缓存权威），邮件标记是立即写。必须先把该用户的余额刷进库，
        // 再标「已领取」；否则崩溃窗口是「邮件已领、物品还在内存里丢了」—— 没有任何记录可重放。
        // 刷失败就让整次领取失败：邮件保持未领取，玩家按原命令身份重试（判重兜住）。
        durabilityBarrier.flushOwner(userId);
        // 物品已落库（本次新增，或判重重放）。这里标记失败也不影响正确性：
        // 邮件仍是未领取，玩家再点一次会被命令判重挡下，然后重新走到这里。
        store.claim(mail, nowMs);
        return ClaimResult.claimed(mail.attachments());
    }

    /** 附件 → 发放项（一次直接映射，不引入中间模型）。 */
    private static List<Item> toItems(List<MailAttachment> attachments) {
        List<Item> items = new java.util.ArrayList<>(attachments.size());
        for (MailAttachment attachment : attachments) {
            items.add(new Item(ItemType.ofStorageName(attachment.type()), attachment.defineId(),
                    attachment.amount()));
        }
        return items;
    }
}
