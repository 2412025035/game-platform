package com.zyd.game.gameserver.user.item;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.zyd.game.misc.item.Item;
import com.zyd.game.misc.item.ItemResult;
import com.zyd.game.misc.item.ItemType;
import com.zyd.game.rpc.peer.PeerCallHandler;
import com.zyd.game.rpc.peer.PeerCallRejectedException;
import com.zyd.game.rpc.peer.contract.PeerBindings;
import com.zyd.game.rpc.useritem.ItemGrantReply;
import com.zyd.game.rpc.useritem.ItemGrantRequest;
import com.zyd.game.rpc.useritem.UserItemCalls;
import com.zyd.game.rpc.useritem.UserItemGrantContract;
import com.zyd.game.gameserver.peer.PeerOperations;

/**
 * <b>入站操作 {@code user.item.grant}：给某个用户发放物品</b>（ITEM04 的写入口）。
 *
 * <h2>它只做三件事</h2>
 * 校验请求形态 → 交给 {@link UserItemService#grant} → 把 {@link ItemResult} 翻成
 * 「定案状态 + 业务结论」。它<b>不做</b>权限判断（那是 GM 的职责）、不做上限判断
 * （在服务里，靠近余额）、不写审计（服务里已经写了）。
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

    /** 物品写服务取值器；返回 {@code null} 表示本进程没有装配（物品库或配置缺失）。 */
    public interface ServiceLookup {
        UserItemService serviceOrNull();
    }

    private PeerItemGrantOperation() {
    }

    /**
     * 登记入站操作。<b>必须在 {@code PeerService} 启动之前调</b>。
     *
     * @param lookup        写服务取值器（生产实现见 {@code EngineRuntimeExtension}）
     * @param expectedToken 期望口令；空串 = 不校验（与快照同口径）
     */
    public static void register(ServiceLookup lookup, String expectedToken) {
        for (Map.Entry<String, PeerCallHandler> entry : bind(lookup, expectedToken).entrySet()) {
            PeerOperations.register(entry.getKey(), entry.getValue());
        }
    }

    /** 绑定出处理器表（包内可见：用例要测口令与未装配分支，而不碰进程级的 {@code PeerOperations}）。 */
    static Map<String, PeerCallHandler> bind(ServiceLookup lookup, String expectedToken) {
        return bind(lookup, expectedToken, UserItemWriteGate.DEFAULT);
    }

    /** 用例入口：注入写闸门（默认实现依赖 {@code UserService}，单测里起不来）。 */
    static Map<String, PeerCallHandler> bind(ServiceLookup lookup, String expectedToken,
                                             UserItemWriteGate gate) {
        String token = expectedToken == null ? "" : expectedToken.trim();
        Map<String, PeerCallHandler> handlers = PeerBindings.bind(UserItemGrantContract.class,
                new GrantService(lookup, gate), UserItemCalls.grantCodecs());
        if (token.isEmpty()) {
            return handlers;
        }
        Map<String, PeerCallHandler> guarded = new LinkedHashMap<>();
        for (Map.Entry<String, PeerCallHandler> entry : handlers.entrySet()) {
            PeerCallHandler delegate = entry.getValue();
            guarded.put(entry.getKey(), call -> {
                if (!token.equals(call.contextOrEmpty("token"))) {
                    // 写操作比读更需要口令：能发东西的人就能凭空造资产。
                    throw new PeerCallRejectedException("BAD_TOKEN",
                            "口令不匹配：" + entry.getKey() + " 只接受配置里 token 一致的对端");
                }
                return delegate.handle(call);
            });
        }
        return guarded;
    }

    /** 契约实现：校验形态 → 调服务 → 翻结果。包内可见，用例可直接构造。 */
    static final class GrantService implements UserItemGrantContract {

        private final ServiceLookup lookup;

        private final UserItemWriteGate gate;

        GrantService(ServiceLookup lookup, UserItemWriteGate gate) {
            this.lookup = lookup;
            this.gate = gate;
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
            ItemChangeContext context;
            try {
                context = ItemChangeContext.of(request.userId(), request.reason(), commandId, items);
            } catch (IllegalArgumentException e) {
                // reason / commandId 形态问题：这是调用方传错，属于确定没执行。
                return new ItemGrantReply(commandId, ItemGrantReply.OUTCOME_REJECTED,
                        ItemResult.PARAM_ERROR.name(), e.getMessage());
            }
            ItemResult result;
            try {
                // 串行化闸门：在线投给用户 Actor，离线按 userId 加锁。
                // 它可能抛 ItemWriteUnknownException（结果未知）—— 这里不接，让框架折成 FAILED，
                // 由 GM 记成「未定案」。折成 REJECTED 会让人换 id 重发 = 重复发放。
                result = gate.call(request.userId(), () -> service.grant(context));
            } catch (ItemWriteRejectedException e) {
                // 归属层拒绝：确定没有执行。MIGRATING 可等切主后按原 id 重试；
                // NOT_OWNER 要先改路由/等切主，重试原命令不会变好。
                return new ItemGrantReply(commandId, ItemGrantReply.OUTCOME_REJECTED,
                        e.reason(), e.getMessage());
            } catch (ItemCommandConflictException e) {
                // 同键不同载荷：确定没执行（判重阶段就挡住了），且不能用同一个 id 再发。
                return new ItemGrantReply(commandId, ItemGrantReply.OUTCOME_REJECTED,
                        "COMMAND_CONFLICT", e.getMessage());
            }
            if (result.isSuccess()) {
                // 不在这里刷库：GM 发放与游戏内写入走同一个节奏（游戏服的 write-behind 周期任务）。
                // 多一条「同步刷」的路径就多一份「什么时候刷、失败怎么算」的语义，
                // 而它换来的只是把崩溃窗口从 1.2 秒缩到 0 —— 那个窗口由对账脚本覆盖。
            }
            return new ItemGrantReply(commandId,
                    result.isSuccess() ? ItemGrantReply.OUTCOME_COMMITTED : ItemGrantReply.OUTCOME_REJECTED,
                    result.name(), result.isSuccess() ? "" : describe(result, request));
        }

        private static Item toItem(ItemGrantRequest.Row row) {
            if (row == null) {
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
