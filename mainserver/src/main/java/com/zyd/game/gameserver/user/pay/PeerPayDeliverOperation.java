package com.zyd.game.gameserver.user.pay;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

import com.zyd.game.gameserver.peer.PeerMailDeliverOperation;
import com.zyd.game.gameserver.peer.PeerOperations;
import com.zyd.game.gameserver.peer.TokenGuard;
import com.zyd.game.gameserver.user.item.ItemChangeContext;
import com.zyd.game.gameserver.user.item.ItemCommandConflictException;
import com.zyd.game.gameserver.user.item.ItemWriteRejectedException;
import com.zyd.game.gameserver.user.item.UserItemService;
import com.zyd.game.gameserver.user.item.UserItemWriteGate;
import com.zyd.game.misc.item.Item;
import com.zyd.game.misc.item.ItemChangeReason;
import com.zyd.game.misc.item.ItemResult;
import com.zyd.game.misc.item.ItemType;
import com.zyd.game.misc.mail.MailAttachment;
import com.zyd.game.misc.mail.MailDraft;
import com.zyd.game.misc.mail.MailType;
import com.zyd.game.rpc.peer.PeerCallHandler;
import com.zyd.game.rpc.peer.PeerCallRejectedException;
import com.zyd.game.rpc.peer.contract.PeerBindings;
import com.zyd.game.rpc.userpay.PayDeliverReply;
import com.zyd.game.rpc.userpay.PayDeliverRequest;
import com.zyd.game.rpc.userpay.PayPayloads;
import com.zyd.game.rpc.userpay.UserPayCalls;
import com.zyd.game.rpc.userpay.UserPayContract;

/**
 * <b>入站操作 {@code user.pay.deliver}：给一笔支付订单发货</b>（支付入口的写入口）。
 *
 * <h2>它只做五件事</h2>
 * 校验请求形态 → 校验载荷摘要自洽 → 解析发货内容 → 按冻结的通道发货
 * （库存走 {@link UserItemService#grant}，邮件走邮箱投递）→ 把结果翻成三态。
 * 它<b>不做</b>支付判断（订单是否真的付过是支付入口的账本说了算）、不改订单状态
 * （{@code pay_order} 在支付入口的库里）。
 *
 * <h2>为什么通道（INVENTORY / MAIL）由请求携带且必须冻结</h2>
 * 同一订单重试时若允许改通道，可能先入包、再补一封邮件，或反过来。
 * 通道在建单时写进 {@code pay_order.DeliverVia}，重试永远带同一个值；
 * 本类只按收到的值执行，<b>不接受「库存失败就改发邮件」</b>这种智能降级 ——
 * 那会让一笔订单的资产出现在两处。
 *
 * <h2>三态</h2>
 * <ul>
 *   <li>写入成功 / 幂等命中 → {@code COMMITTED}（{@code resultCode = OK / DUPLICATE}）；</li>
 *   <li>定义不存在、上限、邮箱未启用、命令冲突 → {@code REJECTED}（附原因，不自动重试）；</li>
 *   <li>写闸门超时 / 存储异常 → <b>原样抛</b>（框架折成 {@code FAILED}），调用方记 {@code UNKNOWN}
 *       并按原 {@code commandId} 重查；折成 {@code REJECTED} 会让人换 id 重发 = 重复发货。</li>
 * </ul>
 *
 * <h2>为什么不复用 {@code user.item.grant}</h2>
 * 支付要绑定订单、金额、渠道与支付时刻，并要有独立审计口径；
 * 复用 GM 发放会让「玩家充值」与「管理员发放」在流水里无法区分，也无法拒绝「同订单换内容」。
 *
 * <p><b>并发</b>：库存路径经 {@link UserItemWriteGate} 串行化（同一用户只有一个写者）；
 * 邮件路径靠 {@code user_mail.Uk_User_SourceCmd}（{@code sourceCommandId}）判重。
 */
public final class PeerPayDeliverOperation {

    /** 操作名：与契约推导出的名字一致（见 {@code UserPayCalls.OPERATION}）。 */
    public static final String OPERATION = UserPayCalls.OPERATION;

    /** 成功且首次执行。 */
    public static final String RESULT_OK = "OK";

    /** 成功但是幂等重放（资产此前已到账）。 */
    public static final String RESULT_DUPLICATE = "DUPLICATE";

    /** 请求自带的摘要与内容不符（调用方改了内容却没改摘要）。 */
    public static final String RESULT_PAYLOAD_MISMATCH = "PAYLOAD_MISMATCH";

    /** 同 commandId 换了内容（被物品命令记录或摘要挡住）。 */
    public static final String RESULT_COMMAND_CONFLICT = "COMMAND_ID_CONFLICT";

    /** 邮箱未启用，邮件通道的订单无法发货（确定没执行）。 */
    public static final String RESULT_MAIL_NOT_AVAILABLE = "MAIL_NOT_AVAILABLE";

    /** 邮件投递的标题/正文：附件就是发货内容。 */
    static final String MAIL_TITLE = "充值到账";

    static final String MAIL_BODY = "您充值的物品已随邮件送达，请及时领取。";

    /** 邮件发送人：能在流水里追到来源，又不暴露内部主机名。 */
    static final String MAIL_OPERATOR = "payment";

    /** 物品写服务取值器；返回 {@code null} 表示本进程没有装配（物品库或配置缺失）。 */
    public interface ServiceLookup {
        UserItemService serviceOrNull();
    }

    private PeerPayDeliverOperation() {
    }

    /**
     * 登记入站操作。<b>必须在 {@code PeerService} 启动之前调</b>。
     *
     * @param lookup        写服务取值器（由 {@code ItemStoreExtension} 装配）
     * @param expectedToken 期望口令；空串 = 不校验（生产必须配置：能凭空造资产）
     * @param mailDelivery  邮件投递端口的延迟解析（每次调用时求值；空 = 邮箱未启用）
     */
    public static void register(ServiceLookup lookup, String expectedToken,
                                Supplier<Optional<PeerMailDeliverOperation.Delivery>> mailDelivery) {
        for (Map.Entry<String, PeerCallHandler> entry : bind(lookup, expectedToken, UserItemWriteGate.DEFAULT,
                mailDelivery).entrySet()) {
            PeerOperations.register(entry.getKey(), entry.getValue());
        }
    }

    /** 绑定出处理器表（包内可见：用例要测口令与未装配分支，而不碰进程级的 {@code PeerOperations}）。 */
    static Map<String, PeerCallHandler> bind(ServiceLookup lookup, String expectedToken,
                                             UserItemWriteGate gate,
                                             Supplier<Optional<PeerMailDeliverOperation.Delivery>> mailDelivery) {
        Map<String, PeerCallHandler> handlers = PeerBindings.bind(UserPayContract.class,
                new DeliverService(lookup, gate, mailDelivery), UserPayCalls.codecs());
        // 能凭空造资产的操作必须校验口令（与 user.item.grant 同一口径）。
        return TokenGuard.guard(handlers, expectedToken);
    }

    /** 契约实现：校验形态 → 校验摘要 → 解析 → 按通道发货 → 翻结果。包内可见，用例可直接构造。 */
    static final class DeliverService implements UserPayContract {

        private final ServiceLookup lookup;

        private final UserItemWriteGate gate;

        private final Supplier<Optional<PeerMailDeliverOperation.Delivery>> mailDelivery;

        DeliverService(ServiceLookup lookup, UserItemWriteGate gate,
                       Supplier<Optional<PeerMailDeliverOperation.Delivery>> mailDelivery) {
            this.lookup = lookup;
            this.gate = gate;
            this.mailDelivery = mailDelivery;
        }

        @Override
        public PayDeliverReply deliver(PayDeliverRequest request) {
            if (request == null) {
                throw new PeerCallRejectedException("BAD_REQUEST", "缺少发货请求");
            }
            // commandId 绑定订单、userId/zoneId/amountCent 为正：PayDeliverRequest 的构造期已校验，
            // 解码路径同样经过构造器，所以这里不需要第二份。
            String commandId = request.commandId();
            if (!PayPayloads.digest(request).equals(request.payloadDigest())) {
                // 内容与摘要不一致：要么调用方改内容没改摘要，要么摘要是随手填的。
                // 不执行；这是可归档的确定结论（不是值得重试的故障）。
                return PayDeliverReply.rejected(commandId, RESULT_PAYLOAD_MISMATCH,
                        "payloadDigest 与规范化载荷不一致：摘要必须覆盖 orderId/userId/zoneId/productId/"
                                + "amountCent/channel/deliverVia/itemsText 全部字段");
            }
            List<Item> items;
            try {
                items = parseItems(request.itemsText());
            } catch (IllegalArgumentException e) {
                return PayDeliverReply.rejected(commandId, ItemResult.PARAM_ERROR.name(), e.getMessage());
            }
            UserItemService service = lookup == null ? null : lookup.serviceOrNull();
            if (service == null) {
                // 装配缺失是部署故障，不是业务结论：不能回 REJECTED，否则支付入口会把它归档成
                // 「这笔充值被业务拒绝」并停止重试，而真实原因是这个进程没接物品库。
                throw new PeerCallRejectedException("ITEM_SERVICE_NOT_AVAILABLE",
                        "本进程未装配物品写服务（需要物品库 + JSONL 配置都在），无法执行支付发货；"
                                + "不要把它当成「被业务拒绝」");
            }
            if (PayDeliverRequest.VIA_MAIL.equals(request.deliverVia())) {
                return mail(request, items);
            }
            return inventory(request, items, service);
        }

        /** 库存通道：在线写库存，离线也写库存（闸门负责在线 Actor / 离线加锁）。 */
        private PayDeliverReply inventory(PayDeliverRequest request, List<Item> items, UserItemService service) {
            String commandId = request.commandId();
            ItemChangeContext context;
            try {
                context = ItemChangeContext.of(request.userId(), ItemChangeReason.PAYMENT, commandId, items);
            } catch (IllegalArgumentException e) {
                return PayDeliverReply.rejected(commandId, ItemResult.PARAM_ERROR.name(), e.getMessage());
            }
            ItemResult result;
            try {
                result = gate.call(request.userId(), () -> service.grant(context));
            } catch (ItemWriteRejectedException e) {
                // 归属层拒绝：确定没执行。MIGRATING 可等切主后按原 id 重试。
                return PayDeliverReply.rejected(commandId, e.reason(), e.getMessage());
            } catch (ItemCommandConflictException e) {
                // 同键不同载荷：确定没执行，且不能换内容用同一个 id 再发。
                return PayDeliverReply.rejected(commandId, RESULT_COMMAND_CONFLICT, e.getMessage());
            }
            // ItemWriteUnknownException 不接：让框架折成 FAILED，调用方记 UNKNOWN 并按原 id 重查。
            if (result.isSuccess()) {
                return PayDeliverReply.committed(commandId,
                        context.replayed() ? RESULT_DUPLICATE : RESULT_OK);
            }
            return PayDeliverReply.rejected(commandId, result.name(), describe(result));
        }

        /**
         * 邮件通道：投递一封待领邮件，不碰库存。
         *
         * <p>幂等由 {@code sourceCommandId = commandId} 与 {@code user_mail.Uk_User_SourceCmd} 闭合：
         * 重放命中同一行，返回空 id（{@code DUPLICATE}），不会多一封信。
         *
         * <p><b>已知边界</b>：邮件表只按 {@code sourceCommandId} 判重、不比对内容，所以「同 id 不同内容」
         * 在这里会表现为 {@code DUPLICATE}（不执行、不重复入箱）。真正的冲突检测在支付入口：
         * 它只投递自己 {@code pay_order} 行里冻结的内容，并对同键不同内容在落账阶段就拒绝。
         */
        private PayDeliverReply mail(PayDeliverRequest request, List<Item> items) {
            String commandId = request.commandId();
            Optional<PeerMailDeliverOperation.Delivery> delivery =
                    mailDelivery == null ? Optional.empty() : mailDelivery.get();
            if (delivery.isEmpty()) {
                return PayDeliverReply.rejected(commandId, RESULT_MAIL_NOT_AVAILABLE,
                        "用户 " + request.userId() + " 的订单走邮件通道，但本进程邮箱未启用："
                                + "库存与邮箱都没有写；启用邮箱后按原命令重试");
            }
            List<MailAttachment> attachments = new ArrayList<>(items.size());
            for (Item item : items) {
                attachments.add(new MailAttachment(item.type().storageName(), item.defineId(), item.amount()));
            }
            long nowMs = System.currentTimeMillis();
            MailType type = MailType.COMPENSATION;
            MailDraft draft;
            try {
                draft = new MailDraft(request.userId(), type, MAIL_TITLE, MAIL_BODY, attachments,
                        MAIL_OPERATOR, ItemChangeReason.PAYMENT, nowMs, nowMs + type.defaultExpiryMs());
            } catch (IllegalArgumentException e) {
                return PayDeliverReply.rejected(commandId, ItemResult.PARAM_ERROR.name(),
                        "支付转邮件的参数不合法：" + e.getMessage());
            }
            Optional<Long> mailId = delivery.get().deliver(commandId, draft);
            return PayDeliverReply.committed(commandId, mailId.isPresent() ? RESULT_OK : RESULT_DUPLICATE);
        }

        /** 解析 {@code type:defineId:amount;...}（与邮件附件同格式）。 */
        private static List<Item> parseItems(String itemsText) {
            List<Item> items = new ArrayList<>();
            for (String segment : itemsText.split(";")) {
                if (segment.isBlank()) {
                    continue;
                }
                String[] parts = segment.trim().split(":");
                if (parts.length != 3) {
                    throw new IllegalArgumentException("发货项必须形如 type:defineId:amount：「" + segment + "」");
                }
                ItemType type = ItemType.ofStorageName(parts[0]);
                int defineId;
                long amount;
                try {
                    defineId = Integer.parseInt(parts[1].trim());
                    amount = Long.parseLong(parts[2].trim());
                } catch (NumberFormatException e) {
                    throw new IllegalArgumentException("发货项的数字非法：「" + segment + "」", e);
                }
                items.add(Item.of(type, defineId, amount));
            }
            if (items.isEmpty()) {
                throw new IllegalArgumentException("itemsText 里没有任何发货项：「" + itemsText + "」");
            }
            return items;
        }

        private static String describe(ItemResult result) {
            return switch (result) {
                case DEFINE_NOT_EXIST -> "物品定义不存在：发货内容里的 defineId 不在本服配置中";
                case DEFINE_DISABLED -> "物品定义已下架：这笔充值无法按原内容发货，需人工处理";
                case EXCEED_LIMIT -> "超出持有上限：玩家已满，需人工处理或改走邮件";
                case NOT_ENOUGH -> "持有不足：发货不该扣减，说明命令方向被改错了";
                case PARAM_ERROR -> "参数非法：发货内容无法解析";
                case SUCCESS -> "";
            };
        }
    }
}
