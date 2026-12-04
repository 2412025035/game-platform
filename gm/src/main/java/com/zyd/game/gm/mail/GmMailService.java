package com.zyd.game.gm.mail;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.LongSupplier;

import com.zyd.game.gm.user.GmItemScopePolicy;
import com.zyd.game.misc.id.IdGenerator;
import com.zyd.game.misc.mail.Mail;
import com.zyd.game.misc.mail.MailAttachment;
import com.zyd.game.misc.mail.MailDraft;
import com.zyd.game.misc.mail.MailType;
import com.zyd.game.misc.mail.outbox.MailOutboxStore;
import com.zyd.game.misc.mail.outbox.OutboxMail;

/**
 * <b>GM 侧发邮件</b>：校验 → 生成 id → 单行 INSERT。不碰玩家库存。
 *
 * <h2>为什么这里没有「发放」</h2>
 * 邮件只是一个「待领清单」。真正加物品发生在玩家领取时（游戏服的 {@code MailboxService}），
 * 那里的命令身份是 {@code mail:<MailId>}，判重由 {@code user_item_command} 闭合。
 * 所以 GM 侧要回答的问题从「发到了没有」变成「邮件写进去没有」，而后者是<b>一条语句</b>。
 *
 * <h2>id 由本类生成（不是自增）</h2>
 * 自增主键要求「插入后立刻回读 id」，那会把这条写入钉成同步执行、进不了定时批量刷库；
 * 而且 {@code LAST_INSERT_ID()} 是连接级状态，用连接池时极易拿到 0（实测踩到）。
 * 所以用 {@link IdGenerator}（单写者用 {@code LocalIdGenerator}；多 GM 实例时切换成号段/Redis 版本）。
 *
 * <h2>顺序：先校验，再 INSERT</h2>
 * 邮箱上限、附件上限、类型规则、发放范围全部在 INSERT 之前判完 ——
 * 插入之后再失败的写入只能靠人工清理，而「GM 页面显示已发送、玩家收不到」最难查。
 *
 * <p><b>并发</b>：无状态；{@link com.zyd.game.misc.mail.MailboxStore} 与 {@link IdGenerator} 要求线程安全。
 */
public final class GmMailService {

    private final MailOutboxStore store;
    private final IdGenerator idGenerator;
    private final GmItemScopePolicy scopePolicy;
    private final LongSupplier clockMs;

    /**
     * @param store        outbox 仓储（{@code platform_gm.gm_mail_outbox}）
     * @param idGenerator  id 生成器（节点号由配置给，同一环境内每进程不同）
     * @param scopePolicy  发放范围白名单（与 GM 直发用同一份，避免两套规则漂移）
     */
    public GmMailService(MailOutboxStore store, IdGenerator idGenerator, GmItemScopePolicy scopePolicy) {
        this(store, idGenerator, scopePolicy, System::currentTimeMillis);
    }

    /** 用例入口：注入时钟，便于测「过期时刻按类型推算」。 */
    GmMailService(MailOutboxStore store, IdGenerator idGenerator, GmItemScopePolicy scopePolicy,
                  LongSupplier clockMs) {
        this.store = Objects.requireNonNull(store, "store 不能为 null");
        this.idGenerator = Objects.requireNonNull(idGenerator, "idGenerator 不能为 null");
        this.scopePolicy = Objects.requireNonNull(scopePolicy, "scopePolicy 不能为 null");
        this.clockMs = Objects.requireNonNull(clockMs, "clockMs 不能为 null");
    }

    /**
     * 受理一封邮件（写 outbox，状态 PENDING）。
     *
     * @param operator 操作员（认证会话产生）
     * @param request  请求体
     * @return 已落库的邮件视图（{@code mailId} 已生成，{@code deliveryStatus=PENDING}）
     * @throws IllegalArgumentException     请求非法（类型、标题、附件、过期时刻）
     * @throws GmItemScopeException         该操作员的发放范围不允许这些附件
     */
    public GmMailView send(String operator, GmMailRequest request) {
        Objects.requireNonNull(request, "request 不能为 null");
        long nowMs = clockMs.getAsLong();
        MailType type = GmMailView.parseType(request.type());
        List<MailAttachment> attachments = toAttachments(request.attachments());

        // 发放范围在插入之前判：插入后再拒只能靠人工清理。
        scopePolicy.check(operator, toScopeRows(attachments));

        // 邮箱上限在投递器里判（只有它连得上玩家分片，能读到真实的未领取数）。
        // 这里按 outbox 计数会把「已投递」也算进去，玩家领完也永远「满了」—— 口径是错的。
        long expireAtMs = request.expireAtMs() != null
                ? request.expireAtMs()
                : nowMs + type.defaultExpiryMs();
        MailDraft draft = new MailDraft(request.userId(), type, request.title(), request.body(),
                attachments, operator, request.reason(), nowMs, expireAtMs);
        Mail mail = draft.withId(idGenerator.next());
        store.insert(mail);
        return GmMailView.of(new OutboxMail(mail, "PENDING", 0, null, null));
    }

    /**
     * 撤回（<b>只能撤回还没投递的</b>；系统公告类型不允许撤回）。
     *
     * @param mailId 邮件
     * @return 撤回后的视图
     * @throws IllegalArgumentException 邮件不存在（{@code null} 也走这里，由调用方转 404）
     * @throws GmMailRejectedException  类型不允许撤回 / 已投递（需要走玩家侧命令）
     */
    public GmMailView withdraw(long mailId) {
        OutboxMail outboxMail = store.find(mailId).orElseThrow(() -> new IllegalArgumentException(
                "没有这封邮件：" + mailId));
        Mail mail = outboxMail.mail();
        if (!mail.type().withdrawable()) {
            throw new GmMailRejectedException(GmMailRejectedException.REASON_TYPE_NOT_WITHDRAWABLE,
                    "类型 " + mail.type() + " 的邮件不允许撤回（撤回公告等于篡改内容）");
        }
        if (!outboxMail.pending()) {
            throw new GmMailRejectedException(GmMailRejectedException.REASON_ALREADY_CLAIMED,
                    "邮件 " + mailId + " 当前状态是 " + outboxMail.deliveryStatus()
                            + "，已不在 outbox：撤回只能在投递前做；已投递的邮件要走玩家侧命令"
                            + "（直接改 outbox 会造成「GM 显示已撤回、玩家还能看到」）");
        }
        if (!store.withdraw(mailId, clockMs.getAsLong())) {
            // 条件 UPDATE 没命中：并发下投递器刚把它投出去，或别人刚撤回。
            throw new GmMailRejectedException(GmMailRejectedException.REASON_ALREADY_CLAIMED,
                    "邮件 " + mailId + " 撤回失败：它刚刚被投递或已被撤回，请重新查询状态");
        }
        return store.find(mailId).map(GmMailView::of).orElseThrow(
                () -> new IllegalStateException("撤回后查不到邮件：" + mailId));
    }

    /** 某个玩家的邮件（GM 视角：未撤回、未过期；已投递的仍显示）。 */
    public List<GmMailView> listFor(long userId, int limit) {
        return store.listVisible(userId, clockMs.getAsLong(), limit).stream()
                .map(GmMailView::of).toList();
    }

    /** 按身份查一封（撤回后也能查到，供页面显示状态）。 */
    public Optional<GmMailView> find(long mailId) {
        return store.find(mailId).map(GmMailView::of);
    }

    private static List<MailAttachment> toAttachments(List<GmMailView.Attachment> attachments) {
        if (attachments == null || attachments.isEmpty()) {
            return List.of();
        }
        List<MailAttachment> result = new java.util.ArrayList<>(attachments.size());
        for (GmMailView.Attachment attachment : attachments) {
            if (attachment == null) {
                throw new IllegalArgumentException("attachments 里有空项");
            }
            result.add(attachment.toDomain());
        }
        return result;
    }

    /** 转成发放范围校验用的行（与 GM 直发同一套白名单）。 */
    private static List<com.zyd.game.gm.user.GmItemCommand.Row> toScopeRows(
            List<MailAttachment> attachments) {
        List<com.zyd.game.gm.user.GmItemCommand.Row> rows =
                new java.util.ArrayList<>(attachments.size());
        for (MailAttachment attachment : attachments) {
            rows.add(new com.zyd.game.gm.user.GmItemCommand.Row(attachment.type(),
                    attachment.defineId(), attachment.amount()));
        }
        return rows;
    }
}
