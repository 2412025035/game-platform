package com.zyd.game.gameserver.peer;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

import com.zyd.game.gameserver.user.mail.MailboxRuntime;
import com.zyd.game.misc.mail.MailAttachment;
import com.zyd.game.misc.mail.MailDeliveryConflictException;
import com.zyd.game.misc.mail.MailDraft;
import com.zyd.game.misc.mail.MailType;
import com.zyd.game.misc.mail.MailAttachments;
import com.zyd.game.rpc.peer.PeerCallHandler;
import com.zyd.game.rpc.peer.contract.PeerBindings;
import com.zyd.game.rpc.usermail.MailSendCalls;
import com.zyd.game.rpc.usermail.MailSendContract;
import com.zyd.game.rpc.usermail.MailSendReply;
import com.zyd.game.rpc.usermail.MailSendRequest;

/** GM 指定玩家邮件的入站操作；保留真实 operator/reason，并按 sourceCommandId 持久判重。 */
public final class PeerMailSendOperation {

    public static final String OPERATION = MailSendCalls.OPERATION;

    @FunctionalInterface
    public interface Delivery {
        Optional<Long> deliver(String sourceCommandId, MailDraft draft);
    }

    private PeerMailSendOperation() {
    }

    public static void register(String expectedToken) {
        bind(() -> MailboxRuntime.service().map(service -> (Delivery) service::deliver),
                expectedToken).forEach(PeerOperations::register);
    }

    static Map<String, PeerCallHandler> bind(Supplier<Optional<Delivery>> mailbox, String token) {
        Map<String, PeerCallHandler> handlers = PeerBindings.bind(MailSendContract.class,
                new Sender(mailbox), MailSendCalls.codecs());
        return TokenGuard.guard(handlers, token);
    }

    private static final class Sender implements MailSendContract {

        private final Supplier<Optional<Delivery>> mailbox;

        private Sender(Supplier<Optional<Delivery>> mailbox) {
            this.mailbox = mailbox;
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
