package com.zyd.game.gameserver.user.mail;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

import com.zyd.game.engine.api.ServerContext;
import com.zyd.game.engine.api.extension.request.pb.ListenCmdPbRequest;
import com.zyd.game.engine.api.log.EngineLogger;
import com.zyd.game.engine.api.session.Session;
import com.zyd.game.gameserver.user.User;
import com.zyd.game.gameserver.user.item.ItemWriteUnknownException;
import com.zyd.game.gameserver.util.MessageUtil;
import com.zyd.game.misc.mail.Mail;
import com.zyd.game.risk.CommandClass;
import com.zyd.game.risk.CommandType;
import com.zyd.game.risk.Feature;
import com.zyd.game.misc.mail.MailAttachment;
import com.zyd.game.protobuf.support.Message;

/**
 * <b>玩家侧邮箱的三条命令</b>（{@code 90_2_*}，定义见
 * {@code game-platform/proto/com/zyd/game/gameserver/user/mail/mail.proto}）：列表 {@value #CMD_LIST}、
 * 标记已读 {@value #CMD_READ}、领取附件 {@value #CMD_CLAIM}。
 *
 * <h2>为什么领取必须在这条链路上、而不是由 GM 直接发</h2>
 * GM 发信只写一行 {@code user_mail}（不碰库存），物品在玩家点「领取」时才真正加账。
 * 这样「GM 发了但玩家没上线」不会变成「库里多了一份没人认领的装备」，
 * 而「谁在什么时候动了资产」仍然只有一条路径（{@code UserItemService}）。
 *
 * <h2>两个执行点：会话 lane 与用户 Actor（领取要跨过去）</h2>
 * 引擎把入站命令分发到<b>会话 lane</b>（{@code MessageAsynHandler#handleRequest} →
 * {@code SessionRequestLane}，同一会话 FIFO）。但会话串行<b>不等于</b>用户串行：
 * GM 直发走的是<b>用户 Actor</b>（{@code UserItemWriteGate}：在线投 Actor、离线按 userId 分片加锁），
 * 两个执行点同时改同一个用户的余额就会破上限或让命令记录重复。
 * 所以三条命令的分工是：
 * <ul>
 *   <li><b>看</b>（列表 / 标记已读）就在会话 lane 上做 —— 只读或单条条件 UPDATE，不需要跨执行点；</li>
 *   <li><b>领取</b>必须经 {@link MailboxService.SerialRunner} 投到该用户的串行上下文，
 *       与 GM 直发排同一个队（实现在 {@code MailboxService.claim}，用例钉住的是它）。</li>
 * </ul>
 *
 * <h2>未启用时回什么</h2>
 * 邮箱库没配（默认部署）时三条命令都回 {@code status=mailDisabled}，
 * 而不是让引擎报「cmd 映射不存在」——「这个部署没有邮箱」是可解释的状态。
 *
 * <p><b>并发</b>：本类无可变状态。三个方法都在各自的会话 lane 上执行，
 * 不同会话可以并发；跨会话共享的只有 {@link MailboxRuntime} 的 {@code volatile} 引用。
 */
@CommandClass(CommandType.READ)
public final class MailListeners {

    /** 列表：{@code MailListRequest} → {@code MailListResponse}。 */
    public static final String CMD_LIST = "90_2_0";

    /** 标记已读：{@code MailReadRequest} → {@code MailReadResponse}。 */
    public static final String CMD_READ = "90_2_1";

    /** 领取附件：{@code MailClaimRequest} → {@code MailClaimResponse}。 */
    public static final String CMD_CLAIM = "90_2_2";

    /** 响应里的状态串：本部署没配邮箱库。 */
    static final String STATUS_DISABLED = "mailDisabled";

    /**
     * {@code outcome} 的第五种取值：<b>结果未知</b>（等该用户串行上下文超时）。
     *
     * <p>为什么不能折成 {@code NOT_CLAIMABLE} 或 {@code CLAIMED}：前者会让玩家以为奖励飞了，
     * 后者会让界面弹「已领取」而物品可能还没加。正确处置是「让客户端稍后按同一封邮件重试」——
     * 命令身份由 {@code MailId} 派生，重试永不重复发放。
     */
    static final String OUTCOME_BUSY = "CLAIM_UNKNOWN";

    private final ServerContext server;

    public MailListeners(ServerContext server) {
        this.server = server;
    }

    /** 列表：未撤回、未过期的邮件（已领取的仍然返回，玩家要看得到自己领过什么）。 */
    @ListenCmdPbRequest(CMD_LIST)
    public void handleList(String cmd, Message requestMsg, Session session) {
        User user = requireLogin(cmd, session);
        if (user == null) {
            return;
        }
        Message response = MessageUtil.create();
        Optional<MailboxService> mailbox = MailboxRuntime.service();
        if (mailbox.isEmpty()) {
            response.putList("mails", List.of());
            response.putInt("unclaimed", 0);
            response.putString("status", STATUS_DISABLED);
            send(cmd, response, session);
            return;
        }
        MailboxService service = mailbox.get();
        int limit = readLimit(requestMsg);
        List<Mail> mails = service.inbox(user.getId(), limit);
        int unclaimed = service.unclaimedCount(user.getId());
        String broadcastStatus = "";
        var broadcast = MailboxRuntime.broadcastService();
        if (broadcast.isPresent()) {
            BroadcastMailboxService.Inbox merged = broadcast.get()
                    .inbox(user.getId(), mails, unclaimed, limit);
            mails = merged.mails();
            unclaimed = merged.unclaimed();
            broadcastStatus = " " + merged.status();
        }
        response.putList("mails", toEntries(mails, service.nowMs()));
        response.putInt("unclaimed", unclaimed);
        response.putString("status", "mails=" + mails.size() + " unclaimed=" + unclaimed + broadcastStatus);
        send(cmd, response, session);
    }

    /** 标记已读：只记首次已读时间，重复标记不改时间（幂等）。 */
    @ListenCmdPbRequest(CMD_READ)
    public void handleRead(String cmd, Message requestMsg, Session session) {
        User user = requireLogin(cmd, session);
        if (user == null) {
            return;
        }
        Message response = MessageUtil.create();
        Optional<MailboxService> mailbox = MailboxRuntime.service();
        if (mailbox.isEmpty()) {
            response.putInt("updated", 0);
            response.putInt("unclaimed", 0);
            response.putString("status", STATUS_DISABLED);
            send(cmd, response, session);
            return;
        }
        MailboxService service = mailbox.get();
        int updated = 0;
        for (long mailId : readMailIds(requestMsg)) {
            if (BroadcastMailboxService.isBroadcastId(mailId)) {
                if (MailboxRuntime.broadcastService()
                        .map(b -> b.markRead(user.getId(), BroadcastMailboxService.broadcastIdOf(mailId)))
                        .orElse(false)) {
                    updated++;
                }
            } else if (service.markRead(user.getId(), mailId)) {
                updated++;
            }
        }
        int unclaimed = service.unclaimedCount(user.getId());
        var broadcastForCount = MailboxRuntime.broadcastService();
        if (broadcastForCount.isPresent()) {
            unclaimed += broadcastForCount.get().unclaimedCount(user.getId()).orElse(0);
        }
        response.putInt("updated", updated);
        response.putInt("unclaimed", unclaimed);
        response.putString("status", "updated=" + updated + " unclaimed=" + unclaimed);
        send(cmd, response, session);
    }

    /**
     * 领取附件。
     *
     * <p>结论四态见 {@link MailboxService.ClaimOutcome}；{@code granted} 只在发放成功时非空，
     * 界面用它弹「获得了 X」。重复领（含崩溃后重试）仍然回 {@code CLAIMED} 但 {@code granted} 为空 ——
     * 物品早已到账，再弹一次会说谎。
     */
    @CommandClass(value = CommandType.VALUE, features = {Feature.MAIL, Feature.REWARD},
            tags = {"mail-claim", "reward"})
    @ListenCmdPbRequest(CMD_CLAIM)
    public void handleClaim(String cmd, Message requestMsg, Session session) {
        User user = requireLogin(cmd, session);
        if (user == null) {
            return;
        }
        Message response = MessageUtil.create();
        Optional<MailboxService> mailbox = MailboxRuntime.service();
        if (mailbox.isEmpty()) {
            response.putString("outcome", STATUS_DISABLED);
            response.putList("granted", List.of());
            response.putString("status", STATUS_DISABLED);
            send(cmd, response, session);
            return;
        }
        long mailId = requestMsg.getLong("mailId");
        MailboxService.ClaimResult result;
        try {
            if (BroadcastMailboxService.isBroadcastId(mailId)) {
                var broadcasts = MailboxRuntime.broadcastService();
                if (broadcasts.isEmpty()) {
                    result = MailboxService.ClaimResult.of(MailboxService.ClaimOutcome.NOT_FOUND);
                } else {
                    result = broadcasts.get().claim(user.getId(),
                            BroadcastMailboxService.broadcastIdOf(mailId));
                }
            } else {
                result = mailbox.get().claim(user.getId(), mailId);
            }
        } catch (ItemWriteUnknownException e) {
            // 投给用户 Actor 超时：可能已经发过。不换身份重试（那会发两次），只让客户端稍后按同一封邮件再点。
            EngineLogger.defaultLog.warn("<MailListeners> 领取结果未知（等用户串行上下文超时），"
                    + "让客户端稍后重试同一封：userId={} mailId={} 原因={}", user.getId(), mailId, e.getMessage());
            response.putString("outcome", OUTCOME_BUSY);
            response.putList("granted", List.of());
            response.putString("status", "claimUnknown:" + e.getMessage());
            send(cmd, response, session);
            return;
        }
        response.putString("outcome", result.outcome().name());
        response.putList("granted", toAttachmentEntries(result.granted()));
        response.putString("status", statusOf(result));
        if (result.outcome() == MailboxService.ClaimOutcome.NOT_FOUND) {
            // 不改状态码（客户端只认 outcome），但要留线索：玩家点了一封不属于自己的邮件
            // 在正常客户端里不会发生，出现即说明界面缓存了别人的 id 或有探测行为。
            EngineLogger.defaultLog.warn("<MailListeners> 领取了不存在/不属于该用户的邮件。userId={} mailId={} session={}",
                    user.getId(), mailId, session);
        }
        send(cmd, response, session);
    }

    /** 一封邮件 → 下行条目。纯函数：只读入参，不碰库、不发包。 */
    static Message toEntry(Mail mail, long nowMs) {
        Message entry = MessageUtil.create();
        entry.putLong("mailId", mail.mailId());
        entry.putString("mailType", mail.type().name());
        entry.putString("title", mail.title());
        entry.putString("body", mail.body());
        entry.putList("attachments", toAttachmentEntries(mail.attachments()));
        entry.putLong("createdAtMs", mail.createdAtMs());
        entry.putLong("expireAtMs", mail.expireAtMs());
        entry.putBool("read", mail.read());
        entry.putBool("claimed", mail.claimed());
        // 由服务端算好下发：客户端自己用 expireAtMs 推会在时钟不同步时与按钮状态打架。
        entry.putBool("claimable", mail.claimableAt(nowMs));
        return entry;
    }

    /** 一批邮件 → 下行条目（保持仓储给的顺序：发送时刻倒序、同刻按 id 倒序）。 */
    static List<Message> toEntries(List<Mail> mails, long nowMs) {
        List<Message> entries = new ArrayList<>(mails.size());
        for (Mail mail : mails) {
            entries.add(toEntry(mail, nowMs));
        }
        return entries;
    }

    /** 附件 → 下行条目。 */
    static List<Message> toAttachmentEntries(List<MailAttachment> attachments) {
        List<Message> entries = new ArrayList<>(attachments.size());
        for (MailAttachment attachment : attachments) {
            Message entry = MessageUtil.create();
            entry.putString("type", attachment.type());
            entry.putInt("defineId", attachment.defineId());
            entry.putLong("amount", attachment.amount());
            entries.add(entry);
        }
        return entries;
    }

    /** 领取结论 → 人读摘要（带拒绝原因，便于玩家反馈「为什么领不了」）。 */
    static String statusOf(MailboxService.ClaimResult result) {
        if (result.itemResult() == null) {
            return result.outcome().name();
        }
        return result.outcome().name() + ":" + result.itemResult().name();
    }

    /** 上行 {@code limit}；没写或非正数按服务端默认值（{@link MailboxService#DEFAULT_PAGE_SIZE}）。 */
    static int readLimit(Message requestMsg) {
        if (!requestMsg.hasValueActually("limit")) {
            return MailboxService.DEFAULT_PAGE_SIZE;
        }
        int limit = requestMsg.getInt("limit");
        return limit <= 0 ? MailboxService.DEFAULT_PAGE_SIZE : limit;
    }

    /** 上行 {@code mailIds}；没写时返回空表（repeated 字段不能走 {@code hasValue}，它会抛）。 */
    static List<Long> readMailIds(Message requestMsg) {
        if (!requestMsg.hasValueActually("mailIds")) {
            return List.of();
        }
        List<Long> ids = requestMsg.getList("mailIds");
        return ids == null ? List.of() : ids;
    }

    private void send(String cmd, Message response, Session session) {
        server.sendCmdPbResponse(cmd, response, Collections.singletonList(session));
    }

    /**
     * 取「这条会话登录的用户」；取不到就记 WARN 并返回 {@code null}（调用方直接 return）。
     *
     * <p>与 {@code UserCommandListeners#requireLogin} 同一判据：会话在「刚登录但属性还没绑上」
     * 的极短窗口里收到业务命令是可能的，把它当异常会让一条正常竞争变成 ERROR 噪音。
     */
    private static User requireLogin(String cmd, Session session) {
        if (!session.isValidated()) {
            EngineLogger.defaultLog.warn("<MailListeners> 会话未验证，忽略命令。cmd={} session={}", cmd, session);
            return null;
        }
        User user = session.getPropValue(User.class);
        if (user == null) {
            EngineLogger.defaultLog.warn("<MailListeners> 会话上没有 User，忽略命令。cmd={} session={}", cmd, session);
        }
        return user;
    }
}
