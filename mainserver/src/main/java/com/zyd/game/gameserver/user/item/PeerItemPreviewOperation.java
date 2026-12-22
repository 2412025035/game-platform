package com.zyd.game.gameserver.user.item;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import com.zyd.game.misc.item.Item;
import com.zyd.game.misc.item.ItemChangeReason;
import com.zyd.game.misc.item.ItemGrantPlan;
import com.zyd.game.rpc.peer.PeerCallHandler;
import com.zyd.game.rpc.peer.PeerCallRejectedException;
import com.zyd.game.rpc.peer.contract.PeerBindings;
import com.zyd.game.rpc.useritem.ItemPreviewReply;
import com.zyd.game.rpc.useritem.ItemPreviewRequest;
import com.zyd.game.rpc.useritem.UserItemCalls;
import com.zyd.game.rpc.useritem.UserItemPreviewContract;
import com.zyd.game.gameserver.peer.PeerOperations;
import com.zyd.game.gameserver.peer.TokenGuard;
import com.zyd.game.gameserver.user.UserService;

/** 入站 {@code user.item.preview}：在用户串行上下文中只读演算。 */
public final class PeerItemPreviewOperation {

    /** 操作名：与契约推导出的名字一致（见 {@code UserItemCalls.OPERATION_PREVIEW}）。 */
    public static final String OPERATION = UserItemCalls.OPERATION_PREVIEW;

    private static final String MAIL_NOTICE =
            "用户当前离线：整单将作为待领邮件投递；玩家领取时才按当时的定义、上限和邮箱状态处理，"
                    + "因此这里不承诺入包时的具体实发/溢出数量。";

    private PeerItemPreviewOperation() {
    }

    public interface ServiceLookup {
        UserItemService serviceOrNull();
    }

    public static void register(ServiceLookup lookup, String token) {
        for (Map.Entry<String, PeerCallHandler> entry : bind(lookup, token).entrySet()) {
            PeerOperations.register(entry.getKey(), entry.getValue());
        }
    }

    static Map<String, PeerCallHandler> bind(ServiceLookup lookup, String token) {
        return bind(lookup, token, UserItemWriteGate.DEFAULT,
                userId -> UserService.instance.isOnline(userId));
    }

    static Map<String, PeerCallHandler> bind(ServiceLookup lookup, String token,
                                             UserItemWriteGate gate,
                                             UserItemWriteGate.OnlineCheck onlineCheck) {
        Map<String, PeerCallHandler> handlers = PeerBindings.bind(UserItemPreviewContract.class,
                new PreviewService(lookup, gate, onlineCheck), UserItemCalls.previewCodecs());
        return TokenGuard.guard(handlers, token);
    }

    static final class PreviewService implements UserItemPreviewContract {

        private final ServiceLookup lookup;
        private final UserItemWriteGate gate;
        private final UserItemWriteGate.OnlineCheck onlineCheck;

        PreviewService(ServiceLookup lookup, UserItemWriteGate gate,
                       UserItemWriteGate.OnlineCheck onlineCheck) {
            this.lookup = lookup;
            this.gate = gate;
            this.onlineCheck = onlineCheck;
        }

        @Override
        public ItemPreviewReply preview(ItemPreviewRequest request) {
            validate(request);
            UserItemService service = lookup == null ? null : lookup.serviceOrNull();
            if (service == null) {
                throw new PeerCallRejectedException("ITEM_SERVICE_NOT_AVAILABLE",
                        "本进程未装配物品写服务，无法预览；不要把它当成空背包或可执行");
            }
            boolean online = onlineCheck.isOnline(request.userId());
            String path = online ? com.zyd.game.rpc.useritem.ItemGrantRequest.PATH_INVENTORY
                    : com.zyd.game.rpc.useritem.ItemGrantRequest.PATH_MAIL;
            if (!online) {
                return mailPreview(request, online, path);
            }
            try {
                return gate.call(request.userId(), () -> inventoryPreview(service, request, online, path));
            } catch (ItemWriteRejectedException e) {
                return new ItemPreviewReply(ItemPreviewReply.OUTCOME_REJECTED, e.reason(), e.getMessage(),
                        request.userId(), online, path, System.currentTimeMillis(), "", 0L, "",
                        List.of(), "");
            }
        }

        private ItemPreviewReply inventoryPreview(UserItemService service, ItemPreviewRequest request,
                                                  boolean online, String path) {
            List<Item> items = toItems(request);
            // 预览没有 commandId；使用一次性演算 id，且 inspectGrant 不会保存任何记录。
            ItemChangeContext context = ItemChangeContext.ofGenerated(request.userId(),
                    request.reason(), items);
            UserItemService.Preview preview = service.inspectGrant(context);
            long now = System.currentTimeMillis();
            if (!preview.result().isSuccess()) {
                return new ItemPreviewReply(ItemPreviewReply.OUTCOME_REJECTED, preview.result().name(),
                        describe(preview.result(), request), request.userId(), online, path, now,
                        instanceId(service, request.userId()), revision(service, request.userId()),
                        service.definitionDigest(context), List.of(), "");
            }
            List<ItemPreviewReply.Row> rows = new ArrayList<>(preview.plans().size());
            for (int i = 0; i < preview.plans().size(); i++) {
                ItemGrantPlan plan = preview.plans().get(i);
                long current = i < preview.currents().size() ? preview.currents().get(i) : 0L;
                rows.add(new ItemPreviewReply.Row(plan.type().storageName(), plan.defineId(),
                        plan.requested(), current,
                        plan.granted(), plan.overflow(), plan.policy().configName(), plan.mailed(),
                        plan.converted() == null ? "" : plan.converted().type().storageName(),
                        plan.converted() == null ? 0 : plan.converted().defineId(),
                        plan.converted() == null ? 0 : plan.converted().amount(),
                        plan.convertedRemainder(), plan.rejected(), plan.rejectReason()));
            }
            return new ItemPreviewReply(ItemPreviewReply.OUTCOME_OK, "SUCCESS", "",
                    request.userId(), online, path, now, instanceId(service, request.userId()),
                    revision(service, request.userId()), service.definitionDigest(context), rows, "");
        }

        private ItemPreviewReply mailPreview(ItemPreviewRequest request, boolean online, String path) {
            List<ItemPreviewReply.Row> rows = new ArrayList<>(request.items().size());
            for (ItemPreviewRequest.Row row : request.items()) {
                rows.add(new ItemPreviewReply.Row(row.type(), row.defineId(), row.amount(), 0L,
                        0L, 0L, "MAIL", 0L, "", 0, 0L, 0L, false, ""));
            }
            return new ItemPreviewReply(ItemPreviewReply.OUTCOME_OK, "MAIL", MAIL_NOTICE,
                    request.userId(), online, path, System.currentTimeMillis(), "", 0L, "",
                    rows, MAIL_NOTICE);
        }

        private static String instanceId(UserItemService service, long userId) {
            return service.cacheInstanceId();
        }

        private static long revision(UserItemService service, long userId) {
            return service.cacheRevision(userId);
        }

        private static List<Item> toItems(ItemPreviewRequest request) {
            List<Item> items = new ArrayList<>(request.items().size());
            for (ItemPreviewRequest.Row row : request.items()) {
                items.add(Item.of(com.zyd.game.misc.item.ItemType.ofStorageName(row.type()),
                        row.defineId(), row.amount()));
            }
            return items;
        }

        private static void validate(ItemPreviewRequest request) {
            if (request == null) {
                throw new PeerCallRejectedException("BAD_REQUEST", "缺少预览请求");
            }
            if (request.userId() <= 0) {
                throw new PeerCallRejectedException("BAD_REQUEST", "userId 必须为正");
            }
            if (request.items() == null || request.items().isEmpty()
                    || request.items().size() > ItemPreviewRequest.MAX_ITEMS) {
                throw new PeerCallRejectedException("BAD_REQUEST", "预览物品项数非法");
            }
            for (ItemPreviewRequest.Row row : request.items()) {
                if (row == null) {
                    throw new PeerCallRejectedException("BAD_REQUEST", "预览物品项里有 null");
                }
                if (row.defineId() <= 0) {
                    throw new PeerCallRejectedException("BAD_REQUEST",
                            "defineId 必须为正：" + row.defineId());
                }
                if (row.amount() <= 0) {
                    throw new PeerCallRejectedException("BAD_REQUEST",
                            "预览数量必须为正：" + row.amount() + "（扣减走另一条命令）");
                }
                try {
                    com.zyd.game.misc.item.ItemType.ofStorageName(row.type());
                } catch (IllegalArgumentException e) {
                    throw new PeerCallRejectedException("BAD_REQUEST", e.getMessage());
                }
            }
            try {
                ItemChangeReason.requireValid(request.reason());
            } catch (IllegalArgumentException e) {
                throw new PeerCallRejectedException("BAD_REQUEST", e.getMessage());
            }
        }

        private static String describe(com.zyd.game.misc.item.ItemResult result,
                                       ItemPreviewRequest request) {
            return switch (result) {
                case DEFINE_NOT_EXIST -> "物品定义不存在，请核对目标服配置";
                case DEFINE_DISABLED -> "物品定义已停用";
                case EXCEED_LIMIT -> "按当前余额与溢出策略，没有任何物品可落地";
                case PARAM_ERROR -> "预览参数非法";
                default -> result.name();
            };
        }
    }
}
