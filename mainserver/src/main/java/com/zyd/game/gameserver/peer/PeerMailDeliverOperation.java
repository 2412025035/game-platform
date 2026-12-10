package com.zyd.game.gameserver.peer;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;

import com.zyd.game.gameserver.user.mail.MailboxService;
import com.zyd.game.misc.item.ItemChangeReason;
import com.zyd.game.misc.mail.MailAttachment;
import com.zyd.game.misc.mail.MailAttachments;
import com.zyd.game.misc.mail.MailDraft;
import com.zyd.game.misc.mail.MailType;
import com.zyd.game.rpc.peer.PeerCallHandler;
import com.zyd.game.rpc.peer.contract.PeerBindings;
import com.zyd.game.rpc.usermail.MailDeliverCalls;
import com.zyd.game.rpc.usermail.MailDeliverContract;
import com.zyd.game.rpc.usermail.MailDeliverReply;
import com.zyd.game.rpc.usermail.MailDeliverRequest;

/**
 * <b>入站操作 {@code user.mail.deliver}：跨服奖励的邮件通道</b>（设计 §7.2 通道 A）。
 *
 * <p><b>为什么默认走邮件而不是直发</b>：邮件把「发奖」拆成「信送到」与「玩家领取」两次动作，
 * 前者是单行插入、后者走已有的「先发物品再标已领」。跨服不碰玩家库存，就不存在
 * 「库存与命令结果共同提交」那个跨表边界。
 *
 * <p><b>幂等由谁保证</b>：{@link MailboxService#deliver} → {@code user_mail.Uk_User_SourceCmd}。
 * 处理器<b>不做</b>内存去重：重启后内存记录消失，而重试恰恰常发生在重启之后。
 *
 * <p><b>为什么投递端口是「按调用解析」的</b>：{@code PeerService} 在邮箱服务之前启动（服务定义在启动时固定），
 * 所以登记时邮箱可能还没就绪。用 {@link Supplier} 在每次调用时解析：没就绪就回
 * {@code MAIL_DISABLED}（可重试的明确结论），而不是启动期硬绑一个可能为空的引用。
 *
 * <p><b>失败语义</b>：
 * <ul>
 *   <li>参数非法 → {@code REJECTED/BAD_REQUEST}（改请求，不要原样重试）；</li>
 *   <li>邮箱未启用 → {@code REJECTED/MAIL_DISABLED}（部署问题，启用后重试）；</li>
 *   <li>存储抛异常 → 原样抛出（{@code FAILED}）：调用方按<b>原 {@code sourceCommandId}</b> 重查/重试，
 *       不要换键；</li>
 *   <li>重复投递 → {@code DUPLICATE}（正常结果）。</li>
 * </ul>
 *
 * <p><b>并发</b>：处理器会被不同 lane 并发调用；实现只依赖线程安全的 {@link MailboxService}。
 */
public final class PeerMailDeliverOperation {

    /** 操作名：与契约推导出来的名字一致（见 {@link MailDeliverCalls#OPERATION}）。 */
    public static final String OPERATION = MailDeliverCalls.OPERATION;

    /** 投递动作端口（生产实现转调 {@code MailboxRuntime}；用例用 lambda）。 */
    public interface Delivery {

        /**
         * @return 新邮件的 {@code MailId}；同一 {@code sourceCommandId} 已投递过时返回空
         */
        Optional<Long> deliver(String sourceCommandId, MailDraft draft);
    }

    private PeerMailDeliverOperation() {
    }

    /**
     * 登记入站操作。<b>必须在 {@code PeerService} 启动之前调</b>（服务定义在启动时固定）。
     *
     * @param delivery 投递动作的延迟解析（每次调用时求值；空 = 邮箱未启用）
     */
    public static void register(Supplier<Optional<Delivery>> delivery) {
        Objects.requireNonNull(delivery, "delivery");
        for (Map.Entry<String, PeerCallHandler> entry : bind(delivery).entrySet()) {
            PeerOperations.register(entry.getKey(), entry.getValue());
        }
    }

    /** 绑定出处理器表（包内可见：用例要能测而不碰进程级登记表）。 */
    static Map<String, PeerCallHandler> bind(Supplier<Optional<Delivery>> delivery) {
        return PeerBindings.bind(MailDeliverContract.class, request -> handle(delivery, request),
                MailDeliverCalls.codecs());
    }

    private static MailDeliverReply handle(Supplier<Optional<Delivery>> delivery,
                                           MailDeliverRequest request) {
        MailType type;
        try {
            type = MailType.valueOf(request.mailType().trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return MailDeliverReply.rejected("BAD_REQUEST");
        }
        List<MailAttachment> attachments;
        MailDraft draft;
        try {
            attachments = MailAttachments.parse(request.attachments());
            long nowMs = System.currentTimeMillis();
            long expireAtMs = request.expireAtMs() > 0 ? request.expireAtMs() : nowMs + type.defaultExpiryMs();
            draft = new MailDraft(request.userId(), type, request.title(), request.body(), attachments,
                    "cross-server", ItemChangeReason.ACTIVITY_REWARD, nowMs, expireAtMs);
        } catch (RuntimeException e) {
            // 解析失败 / 标题正文超长：都是「请求本身不合法」，不能原样重试。
            return MailDeliverReply.rejected("BAD_REQUEST");
        }
        // 先校验请求、再看邮箱是否可用：调用方写错了请求，却收到「邮箱未启用」会去查部署。
        Optional<Delivery> target = delivery.get();
        if (target.isEmpty()) {
            return MailDeliverReply.rejected("MAIL_DISABLED");
        }
        Optional<Long> mailId = target.get().deliver(request.sourceCommandId(), draft);
        return mailId.map(MailDeliverReply::delivered).orElseGet(MailDeliverReply::duplicate);
    }
}
