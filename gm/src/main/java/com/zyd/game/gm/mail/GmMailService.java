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
import com.zyd.game.misc.mail.MailboxStore;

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
 * <p><b>并发</b>：无状态；{@link MailboxStore} 与 {@link IdGenerator} 要求线程安全。
 */
public final class GmMailService {

    private final MailboxStore store;
    private final IdGenerator idGenerator;
    private final GmItemScopePolicy scopePolicy;
    private final int mailboxLimit;
    private final LongSupplier clockMs;

    /**
     * @param store        邮件仓储（{@code platform_mail}）
     * @param idGenerator  id 生成器（节点号由配置给，同一环境内每进程不同）
     * @param scopePolicy  发放范围白名单（与 GM 直发用同一份，避免两套规则漂移）
     * @param mailboxLimit 每人的未领取邮件上限
     */
    public GmMailService(MailboxStore store, IdGenerator idGenerator, GmItemScopePolicy scopePolicy,
                         int mailboxLimit) {
        this(store, idGenerator, scopePolicy, mailboxLimit, System::currentTimeMillis);
    }

    /** 用例入口：注入时钟，便于测「过期时刻按类型推算」。 */
    GmMailService(MailboxStore store, IdGenerator idGenerator, GmItemScopePolicy scopePolicy,
                  int mailboxLimit, LongSupplier clockMs) {
        this.store = Objects.requireNonNull(store, "store 不能为 null");
        this.idGenerator = Objects.requireNonNull(idGenerator, "idGenerator 不能为 null");
        this.scopePolicy = Objects.requireNonNull(scopePolicy, "scopePolicy 不能为 null");
        if (mailboxLimit <= 0) {
            throw new IllegalArgumentException("mailboxLimit 必须为正：" + mailboxLimit);
        }
        this.mailboxLimit = mailboxLimit;
        this.clockMs = Objects.requireNonNull(clockMs, "clockMs 不能为 null");
    }

    /**
     * 发一封邮件。
     *
     * @param operator 操作员（认证会话产生）
     * @param request  请求体
     * @return 已落库的邮件视图（{@code mailId} 已生成）
     * @throws IllegalArgumentException     请求非法（类型、标题、附件、过期时刻）
     * @throws GmItemScopeException         该操作员的发放范围不允许这些附件
     * @throws GmMailRejectedException      邮箱已满
     */
    public GmMailView send(String operator, GmMailRequest request) {
        Objects.requireNonNull(request, "request 不能为 null");
        long nowMs = clockMs.getAsLong();
        MailType type = GmMailView.parseType(request.type());
        List<MailAttachment> attachments = toAttachments(request.attachments());

        // 发放范围在插入之前判：插入后再拒只能靠人工清理。
        scopePolicy.check(operator, toScopeRows(attachments));

        int unclaimed = store.countUnclaimed(request.userId(), nowMs);
        if (unclaimed >= mailboxLimit) {
            throw new GmMailRejectedException(GmMailRejectedException.REASON_MAILBOX_FULL,
                    "玩家 " + request.userId() + " 的未领取邮件已达上限 " + mailboxLimit
                            + " 封，本次不发送。先让玩家领取或清理过期邮件，"
                            + "不要把上限调大来绕过（上限是体验保护，也是库表容量保护）");
        }

        long expireAtMs = request.expireAtMs() != null
                ? request.expireAtMs()
                : nowMs + type.defaultExpiryMs();
        MailDraft draft = new MailDraft(request.userId(), type, request.title(), request.body(),
                attachments, operator, request.reason(), nowMs, expireAtMs);
        Mail mail = draft.withId(idGenerator.next());
        store.insert(mail);
        return GmMailView.of(mail);
    }

    /**
     * 撤回（只能撤回未领取的；系统公告类型不允许撤回）。
     *
     * @param mailId 邮件
     * @return 撤回后的视图
     * @throws IllegalArgumentException 邮件不存在（{@code null} 也走这里，由调用方转 404）
     * @throws GmMailRejectedException  类型不允许撤回 / 已领取
     */
    public GmMailView withdraw(long mailId) {
        Mail mail = store.find(mailId).orElseThrow(() -> new IllegalArgumentException(
                "没有这封邮件：" + mailId));
        if (!mail.type().withdrawable()) {
            throw new GmMailRejectedException(GmMailRejectedException.REASON_TYPE_NOT_WITHDRAWABLE,
                    "类型 " + mail.type() + " 的邮件不允许撤回（撤回公告等于篡改内容）");
        }
        if (mail.claimed()) {
            throw new GmMailRejectedException(GmMailRejectedException.REASON_ALREADY_CLAIMED,
                    "邮件 " + mailId + " 已被领取，不能撤回：撤回已领取等于扣款，那是一条独立命令");
        }
        if (!store.withdraw(mailId, clockMs.getAsLong())) {
            // 条件 UPDATE 没命中：并发下别人刚撤回 / 刚领取。
            throw new GmMailRejectedException(GmMailRejectedException.REASON_ALREADY_CLAIMED,
                    "邮件 " + mailId + " 撤回失败：它刚刚被领取或已被撤回，请重新查询状态");
        }
        return store.find(mailId).map(GmMailView::of).orElseThrow(
                () -> new IllegalStateException("撤回后查不到邮件：" + mailId));
    }

    /** 某个玩家的邮件（GM 视角：未撤回、未过期；已领取的仍显示）。 */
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
