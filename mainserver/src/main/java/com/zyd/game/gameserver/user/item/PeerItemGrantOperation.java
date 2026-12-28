package com.zyd.game.gameserver.user.item;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

import com.zyd.game.misc.item.Item;
import com.zyd.game.misc.item.ItemResult;
import com.zyd.game.misc.item.ItemType;
import com.zyd.game.misc.mail.MailAttachment;
import com.zyd.game.misc.mail.MailDraft;
import com.zyd.game.misc.mail.MailType;
import com.zyd.game.rpc.peer.PeerCallHandler;
import com.zyd.game.rpc.peer.PeerCallRejectedException;
import com.zyd.game.rpc.peer.contract.PeerBindings;
import com.zyd.game.rpc.useritem.ItemGrantConfirmation;
import com.zyd.game.rpc.useritem.ItemGrantReply;
import com.zyd.game.rpc.useritem.ItemGrantRequest;
import com.zyd.game.rpc.useritem.UserItemCalls;
import com.zyd.game.rpc.useritem.UserItemGrantContract;
import com.zyd.game.gameserver.peer.PeerMailDeliverOperation;
import com.zyd.game.gameserver.peer.PeerOperations;
import com.zyd.game.gameserver.peer.TokenGuard;
import com.zyd.game.gameserver.user.UserService;
import com.zyd.game.gameserver.user.mail.MailboxRuntime;

/**
 * <b>入站操作 {@code user.item.grant}：给某个用户发放物品</b>（ITEM04 的写入口）。
 *
 * <h2>它只做四件事</h2>
 * 校验请求形态 → 判用户在线 → <b>在线</b>交给 {@link UserItemService#grant}、<b>离线</b>写成
 * 待领邮件 → 把结果翻成「定案状态 + 业务结论」。它<b>不做</b>权限判断（那是 GM 的职责）、
 * 不做上限判断（在服务里，靠近余额）、不写审计（服务里已经写了）。
 *
 * <h2>为什么离线用户走邮件而不是直接写库存</h2>
 * 离线直写库存等于给 GM 开第二条写库存的路（口径见
  * {@code archive/plans/done/generic-item-system-2026-11-24.md} §3.3）：那条路没有 Actor、没有上限判断的
 * 现场、也没有「玩家登录后领取」这一步，一旦写错只能靠对账发现。邮件把「发」拆成
 * 「信送到」与「玩家登录后领取」，领取仍走 {@code MailboxService}
 * —— <b>库存只有一条写路径</b>。
 *
 * <p>判定时点固定在<b>受理时</b>：判定在线后用户掉线，允许这一笔按在线路径执行完（闸门会等
 * Actor 或按 userId 加锁，不会写坏）；判定离线后用户上线，邮件照发，玩家在邮箱里领取。
 *
 * <h2>为什么业务拒绝不抛异常</h2>
 * 「超出上限」是正常的业务结论，调用方要显示给人看。抛出去会被框架折成 {@code FAILED}，
 * 而 {@code FAILED} 在调用方看来是「服务端故障、值得重试」—— 两种动作完全相反：
 * 一个该归档，一个该按原 {@code commandId} 重查。所以只有<b>部署故障</b>才抛。
 *
 * <h2>为什么 {@code commandId} 缺失直接拒绝而不是补一个</h2>
 * 补一个就等于「服务端自己造命令身份」，上游重试时带着旧 id 来、服务端却已经执行过
 * 另一个 id 的命令 —— 判重永远查不到记录，多发不会报错。这条线在
 * {@link ItemChangeContext#of(long, String, String, List)} 里也拦了一次，
 * 这里是<b>跨进程的第一道闸</b>，必须在解码后立刻拦。
 *
 * <p><b>并发</b>：{@link UserItemService} 的写路径要求「同一用户只有一个写者」。
 * 互调框架的线程池可能并发进来，所以这里经 {@link UserItemWriteGate} 串行化：
 * <b>在线投给该用户自己的 Actor，离线按 userId 加锁</b>。
 * 闸门超时会抛 {@link ItemWriteUnknownException}（结果未知），由框架折成 {@code FAILED} ——
 * 调用方对 {@code FAILED} 的动作是「按原 {@code commandId} 重查」，不是换 id 重发。
 *
 * <p><b>成功即返回，不等落盘</b>（2026-11-30 用户定）：物品写先进内存、按游戏服自己的节奏
 * 批量刷库，GM 发放<b>不</b>再同步刷一次 —— 发放与游戏内消耗走同一个节奏，没有第二条写路径。
 * 代价是 {@code COMMITTED} 的含义是「已在内存中生效」而不是「已写库」：
 * 进程崩溃最多丢「刷库间隔 + 节拍」（默认 1.2 秒）内的变更，这个窗口由
 * 「崩溃窗口对账脚本」（待办）覆盖，不靠同步刷库。
 */
public final class PeerItemGrantOperation {

    /** 操作名：与契约推导出的名字一致（见 {@code UserItemCalls.OPERATION_GRANT}）。 */
    public static final String OPERATION = UserItemCalls.OPERATION_GRANT;

    /**
     * 离线转邮件的业务结论码：{@code COMMITTED} + 它 = <b>资产已进邮箱，尚未入包</b>。
     *
     * <p>单独给一个结论码是为了让 GM 的流水能区分「发放完成」与「发放完成但等玩家领取」——
     * 两者都不该重试，但排障时要能一眼看出东西在哪。
     */
    public static final String RESULT_MAILED = "MAILED";

    /** 邮箱未启用时离线发放的结论码（确定没执行：库存与邮箱都没写）。 */
    public static final String RESULT_MAIL_NOT_AVAILABLE = "MAIL_NOT_AVAILABLE";

    /** 离线转邮件的标题（玩家在邮箱列表里看到的就是它）。 */
    static final String MAIL_TITLE = "物品发放";

    /** 离线转邮件的正文：附件就是发放内容，正文只解释来源。 */
    static final String MAIL_BODY = "管理员发放的物品，请及时领取。";

    /** 物品写服务取值器；返回 {@code null} 表示本进程没有装配（物品库或配置缺失）。 */
    public interface ServiceLookup {
        UserItemService serviceOrNull();
    }

    private PeerItemGrantOperation() {
    }

    /**
     * 登记入站操作。<b>必须在 {@code PeerService} 启动之前调</b>。
     *
     * @param lookup        写服务取值器（写服务由 {@code ItemStoreExtension} 装配，入站登记见 {@code PeerExtension}）
     * @param expectedToken 期望口令；空串 = 不校验（与快照同口径）
     */
    public static void register(ServiceLookup lookup, String expectedToken) {
        for (Map.Entry<String, PeerCallHandler> entry : bind(lookup, expectedToken).entrySet()) {
            PeerOperations.register(entry.getKey(), entry.getValue());
        }
    }

    /** 绑定出处理器表（包内可见：用例要测口令与未装配分支，而不碰进程级的 {@code PeerOperations}）。 */
    static Map<String, PeerCallHandler> bind(ServiceLookup lookup, String expectedToken) {
        return bind(lookup, expectedToken, UserItemWriteGate.DEFAULT,
                userId -> UserService.instance.isOnline(userId),
                PeerItemGrantOperation::mailboxDelivery);
    }

    /**
     * 用例入口：注入写闸门、在线判定与邮件投递。
     *
     * <p>后两个端口的默认实现分别依赖 {@code UserService} 与 {@code MailboxRuntime}，
     * 单测里两者都起不来，所以必须能替换。
     */
    static Map<String, PeerCallHandler> bind(ServiceLookup lookup, String expectedToken,
                                             UserItemWriteGate gate,
                                             UserItemWriteGate.OnlineCheck onlineCheck,
                                             Supplier<Optional<PeerMailDeliverOperation.Delivery>> mailDelivery) {
        Map<String, PeerCallHandler> handlers = PeerBindings.bind(UserItemGrantContract.class,
                new GrantService(lookup, gate, onlineCheck, mailDelivery), UserItemCalls.grantCodecs());
        // 写操作比读更需要口令：能发东西的人就能凭空造资产 —— 生产部署务必配置 token。
        return TokenGuard.guard(handlers, expectedToken);
    }

    /**
     * 生产邮件投递端口：<b>每次调用时解析</b> {@link MailboxRuntime}。
     *
     * <p>登记发生在 {@code PeerService} 启动之前，而邮箱服务在 {@code startMailbox()} 才装；
     * 先绑一个引用会把「谁先初始化」变成隐性前置条件（与 {@code user.mail.deliver} 同一做法）。
     */
    private static Optional<PeerMailDeliverOperation.Delivery> mailboxDelivery() {
        return MailboxRuntime.service().map(service -> service::deliver);
    }

    /** 契约实现：校验形态 → 判在线 → 调服务或走邮件 → 翻结果。包内可见，用例可直接构造。 */
    static final class GrantService implements UserItemGrantContract {

        private final ServiceLookup lookup;

        private final UserItemWriteGate gate;

        private final UserItemWriteGate.OnlineCheck onlineCheck;

        private final Supplier<Optional<PeerMailDeliverOperation.Delivery>> mailDelivery;

        GrantService(ServiceLookup lookup, UserItemWriteGate gate,
                     UserItemWriteGate.OnlineCheck onlineCheck,
                     Supplier<Optional<PeerMailDeliverOperation.Delivery>> mailDelivery) {
            this.lookup = lookup;
            this.gate = gate;
            this.onlineCheck = onlineCheck;
            this.mailDelivery = mailDelivery;
        }

        @Override
        public ItemGrantReply grant(ItemGrantRequest request) {
            if (request == null) {
                throw new PeerCallRejectedException("BAD_REQUEST", "缺少发放请求");
            }
            String commandId = requireCommandId(request.commandId());
            if (request.userId() <= 0) {
                throw new PeerCallRejectedException("BAD_REQUEST", "userId 必须为正：" + request.userId());
            }
            if (request.items() == null || request.items().isEmpty()) {
                throw new PeerCallRejectedException("BAD_REQUEST", "一次发放至少要有一项物品");
            }
            if (request.items().size() > ItemGrantRequest.MAX_ITEMS) {
                throw new PeerCallRejectedException("BAD_REQUEST", "发放项数 " + request.items().size()
                        + " 超过上限 " + ItemGrantRequest.MAX_ITEMS);
            }
            List<Item> items = new ArrayList<>(request.items().size());
            for (ItemGrantRequest.Row row : request.items()) {
                items.add(toItem(row));
            }
            UserItemService service = lookup == null ? null : lookup.serviceOrNull();
            if (service == null) {
                // 装配缺失是部署故障，不是业务结论：不能回 REJECTED，否则 GM 会把它归档成
                // 「这次发放被业务拒绝」，而真实原因是这个进程根本没接物品库。
                throw new PeerCallRejectedException("ITEM_SERVICE_NOT_AVAILABLE",
                        "本进程未装配物品写服务（需要物品库 + JSONL 配置都在），无法执行发放；"
                                + "不要把它当成「被业务拒绝」");
            }
            if (com.zyd.game.misc.item.ItemChangeReason.RECLAIM.equals(request.reason())
                    && (request.operator() == null || request.operator().isBlank())) {
                return new ItemGrantReply(commandId, ItemGrantReply.OUTCOME_REJECTED,
                        ItemResult.PARAM_ERROR.name(),
                        "RECLAIM（追缴/透支）命令必须携带非空 operator，保证负余额可解释", 0L);
            }
            ItemChangeContext context;
            try {
                context = ItemChangeContext.of(request.userId(), request.reason(), commandId, items,
                        request.operator());
            } catch (IllegalArgumentException e) {
                // reason / commandId 形态问题：这是调用方传错，属于确定没执行。
                return new ItemGrantReply(commandId, ItemGrantReply.OUTCOME_REJECTED,
                        ItemResult.PARAM_ERROR.name(), e.getMessage(), 0L);
            }
            ItemGrantConfirmation confirmation = request.confirmation();
            if (confirmation == null) {
                // 旧 v1 请求：保留「按本次在线状态选择路径」的兼容行为。
                if (!onlineCheck.isOnline(request.userId())) {
                    // 离线：不碰库存，只写一封待领邮件（2026-12-11 裁决 D1）。
                    return mailOffline(request, commandId);
                }
            } else if (ItemGrantRequest.PATH_MAIL.equals(confirmation.deliveryPath())) {
                // 预览/审批确认时已固定为邮件：后续首次执行与重试都不得因玩家上线改走库存。
                return mailOffline(request, commandId);
            }
            // PATH_INVENTORY（或旧协议在线分支）：经用户所有者串行写库存。
            ItemResult result;
            long[] revisionAfter = new long[] {0L};
            try {
                // 串行化闸门：在线投给用户 Actor，离线按 userId 加锁。
                // 它可能抛 ItemWriteUnknownException（结果未知）—— 这里不接，让框架折成 FAILED，
                // 由 GM 记成「未定案」。折成 REJECTED 会让人换 id 重发 = 重复发放。
                result = gate.call(request.userId(), () -> {
                    ItemResult applied = service.grant(context, previewGuard(request));
                    if (applied.isSuccess()) {
                        // 同一次串行执行内取执行后的缓存修订，GM 用作「后修订」观测。
                        revisionAfter[0] = service.cacheRevision(request.userId());
                    }
                    return applied;
                });
            } catch (ItemWriteRejectedException e) {
                // 归属层拒绝：确定没有执行。MIGRATING 可等切主后按原 id 重试；
                // NOT_OWNER 要先改路由/等切主，重试原命令不会变好。
                return new ItemGrantReply(commandId, ItemGrantReply.OUTCOME_REJECTED,
                        e.reason(), e.getMessage(), 0L);
            } catch (ItemCommandConflictException e) {
                // 同键不同载荷：确定没执行（判重阶段就挡住了），且不能用同一个 id 再发。
                return new ItemGrantReply(commandId, ItemGrantReply.OUTCOME_REJECTED,
                        "COMMAND_CONFLICT", e.getMessage(), 0L);
            } catch (ItemPreviewStaleException e) {
                // 审批后定义/库存变了：确定没执行。GM 要重新预览再审批，不能换 id 重发。
                return new ItemGrantReply(commandId, ItemGrantReply.OUTCOME_REJECTED,
                        ItemPreviewStaleException.REASON, e.getMessage(), 0L);
            }
            if (result.isSuccess()) {
                // 不在这里刷库：GM 发放与游戏内写入走同一个节奏（游戏服的 write-behind 周期任务）。
                // 多一条「同步刷」的路径就多一份「什么时候刷、失败怎么算」的语义，
                // 而它换来的只是把崩溃窗口从 1.2 秒缩到 0 —— 那个窗口由对账脚本覆盖。
            }
            return new ItemGrantReply(commandId,
                    result.isSuccess() ? ItemGrantReply.OUTCOME_COMMITTED : ItemGrantReply.OUTCOME_REJECTED,
                    result.name(), result.isSuccess() ? "" : describe(result, request),
                    result.isSuccess() ? revisionAfter[0] : 0L);
        }
        /**
         * 离线用户的发放：写成「待领邮件」，<b>不碰库存</b>。
         *
         * <p>幂等由 {@code user_mail.Uk_User_SourceCmd} 闭合：{@code sourceCommandId} 就是本次的
         * {@code commandId}，重放只会命中同一行 —— 不会多一封邮件，也不需要额外的判重表。
         *
         * <p>邮箱未启用时回 {@code REJECTED / MAIL_NOT_AVAILABLE}：此刻库存与邮箱都没写，
         * 是<b>确定没执行</b>。运维启用邮箱后重新受理即可 —— 旧的那条命令一个字节都没写，
         * 所以不存在重复发放。
         */
        private ItemGrantReply mailOffline(ItemGrantRequest request, String commandId) {
            if (request.operator() == null || request.operator().isBlank()) {
                // 邮件要求「有发送人才能追责」；GM 侧一定会带，这里只是把缺失折成可归档的结论。
                return new ItemGrantReply(commandId, ItemGrantReply.OUTCOME_REJECTED,
                        ItemResult.PARAM_ERROR.name(),
                        "缺少 operator：离线用户改走邮件，邮件必须能追到发送人", 0L);
            }
            List<MailAttachment> attachments = new ArrayList<>(request.items().size());
            for (ItemGrantRequest.Row row : request.items()) {
                attachments.add(new MailAttachment(row.type(), row.defineId(), row.amount()));
            }
            Optional<PeerMailDeliverOperation.Delivery> delivery =
                    mailDelivery == null ? Optional.empty() : mailDelivery.get();
            if (delivery.isEmpty()) {
                return new ItemGrantReply(commandId, ItemGrantReply.OUTCOME_REJECTED,
                        RESULT_MAIL_NOT_AVAILABLE,
                        "用户 " + request.userId() + " 当前离线，发放必须走邮件，但本进程邮箱未启用（"
                                + MailboxRuntime.unavailableReason().orElse("原因未知")
                                + "）：库存与邮箱都没有写；启用邮箱后请重新受理这笔发放", 0L);
            }
            MailType type = MailType.COMPENSATION;
            long nowMs = System.currentTimeMillis();
            MailDraft draft;
            try {
                draft = new MailDraft(request.userId(), type, MAIL_TITLE, MAIL_BODY, attachments,
                        request.operator(), request.reason(), nowMs, nowMs + type.defaultExpiryMs());
            } catch (IllegalArgumentException e) {
                // 附件项数/金额在 MailAttachment 构造期已校验，这里兜的是标题/正文/有效期形态。
                return new ItemGrantReply(commandId, ItemGrantReply.OUTCOME_REJECTED,
                        ItemResult.PARAM_ERROR.name(), "离线转邮件的参数不合法：" + e.getMessage(), 0L);
            }
            Optional<Long> mailId = delivery.get().deliver(commandId, draft);
            return new ItemGrantReply(commandId, ItemGrantReply.OUTCOME_COMMITTED, RESULT_MAILED,
                    mailId.map(id -> "用户 " + request.userId() + " 当前离线，已转为邮件（MailId=" + id
                                    + "），玩家登录后在邮箱领取")
                            .orElseGet(() -> "用户 " + request.userId() + " 当前离线，本次已转为邮件"
                                    + "（同一 commandId 之前已投递过，未重复入箱）"), 0L);
        }

        /**
         * 请求里的确认上下文 → 服务层的新鲜度守卫。
         *
         * <p>{@code null}（旧 v1 调用 / 免审批）表示不做复核，与 C4 之前一致。
         * {@code checkFreshness=false} 的重试仍携带路径与上下文，服务层据此只跳过复核。
         */
        private static PreviewGuard previewGuard(ItemGrantRequest request) {
            ItemGrantConfirmation confirmation = request.confirmation();
            if (confirmation == null) {
                return null;
            }
            return new PreviewGuard(confirmation.cacheInstanceId(), confirmation.cacheRevision(),
                    confirmation.definitionDigest(), confirmation.checkFreshness());
        }

        private static Item toItem(ItemGrantRequest.Row row) {            if (row == null) {
                throw new PeerCallRejectedException("BAD_REQUEST", "发放项里有 null");
            }
            ItemType type = parseType(row.type());
            if (row.defineId() <= 0) {
                throw new PeerCallRejectedException("BAD_REQUEST", "defineId 必须为正：" + row.defineId());
            }
            if (row.amount() <= 0) {
                // 数量为 0 / 负数在 Item.of 里也会抛，但那里抛的是 IllegalArgumentException，
                // 会被框架折成 FAILED（= 值得重试）。这里提前折成 BAD_REQUEST（= 调用方传错）。
                throw new PeerCallRejectedException("BAD_REQUEST",
                        "发放数量必须为正：" + row.amount() + "（扣减走另一条命令）");
            }
            return Item.of(type, row.defineId(), row.amount());
        }

        private static ItemType parseType(String typeName) {
            for (ItemType type : ItemType.values()) {
                if (type.storageName().equals(typeName)) {
                    return type;
                }
            }
            throw new PeerCallRejectedException("BAD_REQUEST", "未知的物品种类：「" + typeName
                    + "」（两端 ItemType.storageName 不一致？改它需要数据迁移）");
        }

        private static String requireCommandId(String commandId) {
            if (commandId == null || commandId.isBlank()) {
                throw new PeerCallRejectedException("BAD_REQUEST",
                        "缺少 commandId：命令身份必须由调用方生成并携带 —— 服务端补一个会让重试变成新命令，"
                                + "判重失效、重复发放");
            }
            return commandId;
        }

        /** 把业务结论翻成人读说明。给人看的东西，不要只回一个枚举名。 */
        private static String describe(ItemResult result, ItemGrantRequest request) {
            return switch (result) {
                case DEFINE_NOT_EXIST -> "物品定义不存在：" + summarize(request);
                case DEFINE_DISABLED -> "物品定义已下架：" + summarize(request);
                case EXCEED_LIMIT -> "超出持有上限：" + summarize(request);
                case NOT_ENOUGH -> "持有不足：" + summarize(request);
                case PARAM_ERROR -> "参数非法：" + summarize(request);
                case SUCCESS -> "";
            };
        }

        private static String summarize(ItemGrantRequest request) {
            StringBuilder text = new StringBuilder();
            for (ItemGrantRequest.Row row : request.items()) {
                if (text.length() > 0) {
                    text.append(", ");
                }
                text.append(row.type()).append(':').append(row.defineId()).append('x').append(row.amount());
            }
            return text.toString();
        }
    }
}
