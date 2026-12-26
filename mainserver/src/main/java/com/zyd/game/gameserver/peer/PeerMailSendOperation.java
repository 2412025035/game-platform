package com.zyd.game.gameserver.peer;

import com.zyd.game.gameserver.user.mail.MailboxRuntime;
import com.zyd.game.misc.mail.MailAttachment;
import com.zyd.game.misc.mail.MailAttachments;
import com.zyd.game.misc.mail.MailDeliveryConflictException;
import com.zyd.game.misc.mail.MailDraft;
import com.zyd.game.misc.mail.MailType;
import com.zyd.game.rpc.peer.PeerCallHandler;
import com.zyd.game.rpc.peer.contract.PeerBindings;
import com.zyd.game.rpc.usermail.MailSendCalls;
import com.zyd.game.rpc.usermail.MailSendContract;
import com.zyd.game.rpc.usermail.MailSendReply;
import com.zyd.game.rpc.usermail.MailSendRequest;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * GM 指定玩家邮件的入站操作；保留真实 operator/reason，并按 sourceCommandId 持久判重。
 *
 * <p><b>多节点</b>：收件人不在本进程承载的区服时，由 {@link Forwarder} 把同一请求转到归属节点
 * （见 {@link PeerMailSendForwarder}）；转发返回空表示收件人归本进程（或未启用跨节点路由），
 * 继续本地投递。
 */
public final class PeerMailSendOperation {

    public static final String OPERATION = MailSendCalls.OPERATION;

    @FunctionalInterface
    public interface Delivery {
        Optional<Long> deliver(String sourceCommandId, MailDraft draft);
    }

    public static void register(String expectedToken) {
        register(expectedToken, null);
    }

    private PeerMailSendOperation() {
    }

    /**
     * 登记入站操作（含可选跨节点转发）。
     *
     * @param forwarder 转发器；{@code null} = 只做本地投递（单服 / 未配置节点路由）
     */
    public static void register(String expectedToken, Forwarder forwarder) {
        bind(() -> MailboxRuntime.service().map(service -> (Delivery) service::deliver),
                expectedToken, forwarder).forEach(PeerOperations::register);
    }

    static Map<String, PeerCallHandler> bind(Supplier<Optional<Delivery>> mailbox, String token) {
        return bind(mailbox, token, null);
    }

    static Map<String, PeerCallHandler> bind(Supplier<Optional<Delivery>> mailbox, String token,
                                             Forwarder forwarder) {
        Map<String, PeerCallHandler> handlers = PeerBindings.bind(MailSendContract.class,
                new Sender(mailbox, forwarder), MailSendCalls.codecs());
        return TokenGuard.guard(handlers, token);
    }

    /**
     * 跨节点转发入口。
     *
     * @return 对端应答；<b>空</b> = 收件人归本进程（或未启用跨节点路由），调用方继续本地投递
     * @throws RuntimeException 转发过程失败（结果未知，由框架折成 {@code FAILED}）
     */
    @FunctionalInterface
    public interface Forwarder {
        Optional<MailSendReply> forward(MailSendRequest request);
    }

    private static final class Sender implements MailSendContract {

        private final Supplier<Optional<Delivery>> mailbox;

        private final Forwarder forwarder;

        private Sender(Supplier<Optional<Delivery>> mailbox, Forwarder forwarder) {
            this.mailbox = mailbox;
            this.forwarder = forwarder;
        }

        @Override
        public MailSendReply send(MailSendRequest request) {
            if (request == null || request.userId() <= 0) {
                return MailSendReply.rejected("BAD_REQUEST", "缺少 userId");
            }
            MailType type;
            try {
                type = MailType.valueOf(request.mailType().trim().toUpperCase(java.util.Locale.ROOT));
            } catch (RuntimeException e) {
                return MailSendReply.rejected("BAD_REQUEST", "未知邮件类型");
            }
            List<MailAttachment> attachments;
            try {
                attachments = MailAttachments.parse(request.attachments());
            } catch (RuntimeException e) {
                return MailSendReply.rejected("BAD_REQUEST", e.getMessage());
            }
            try {
                long now = System.currentTimeMillis();
                MailDraft draft = new MailDraft(request.userId(), type, request.title(), request.body(),
                        attachments, request.operator(), request.reason(), now, request.expireAtMs());
                if (forwarder != null) {
                    // 收件人不归本进程时先转到归属节点；本地投递放在转发之后，
                    // 因为入口节点看不到别的节点的路由表，只有转发判定才能区分「本机/远端」。
                    Optional<MailSendReply> forwarded = forwarder.forward(request);
                    if (forwarded.isPresent()) {
                        return forwarded.get();
                    }
                }
                Optional<Delivery> service = mailbox.get();
                if (service.isEmpty()) {
                    return MailSendReply.rejected("MAIL_DISABLED", "本进程未启用邮箱或物品写服务");
                }
                Optional<Long> mailId = service.get().deliver(request.sourceCommandId(), draft);
                return mailId.map(MailSendReply::delivered)
                        .orElseGet(() -> MailSendReply.duplicate(0L));
            } catch (MailDeliveryConflictException e) {
                return MailSendReply.rejected("SOURCE_CONFLICT", e.getMessage());
            } catch (IllegalArgumentException e) {
                return MailSendReply.rejected("BAD_REQUEST", e.getMessage());
            }
        }
    }
}
