package com.zyd.game.gameserver.user.item;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.zyd.game.gameserver.peer.PeerOperations;
import com.zyd.game.misc.item.Item;
import com.zyd.game.misc.item.ItemResult;
import com.zyd.game.misc.item.ItemType;
import com.zyd.game.rpc.peer.PeerCallHandler;
import com.zyd.game.rpc.peer.PeerCallRejectedException;
import com.zyd.game.rpc.peer.contract.PeerBindings;
import com.zyd.game.rpc.useritem.ItemExchangeReply;
import com.zyd.game.rpc.useritem.ItemExchangeRequest;
import com.zyd.game.rpc.useritem.UserItemCalls;
import com.zyd.game.rpc.useritem.UserItemExchangeContract;

/**
 * <b>入站操作 {@code user.item.exchange}：同一用户先扣后发</b>。
 *
 * <p>本层只做跨进程参数校验、口令校验、用户串行化与结论翻译；兑换语义全部在
 * {@link UserItemExchangeService}。它不复用 {@code user.item.grant} 的离线邮件分支：
 * 兑换必须先扣 A，离线把「发 B」转成邮件会让扣减与兑换意图脱节，也会绕开同一个
 * {@code exchangeId} 的两条命令记录。离线用户仍可由 {@link UserItemWriteGate} 按 userId
 * 加锁执行；调用方必须理解这是直接改库存，而不是 GM 补偿邮件。
 *
 * <p><b>业务结论与故障分开</b>：不足、定义问题、发放上限、同单号换载荷都在应答里定案；
 * 未装配是部署故障；闸门超时/中断可能已执行，继续抛给框架折成失败，调用方按原单号重查，
 * 绝不能换成「未执行」。
 */
public final class PeerItemExchangeOperation {

    /** 操作名：与契约推导值一致。 */
    public static final String OPERATION = UserItemCalls.OPERATION_EXCHANGE;

    /** 兑换服务取值器；返回 null 表示本进程未装配物品写服务。 */
    public interface ServiceLookup {
        UserItemExchangeService exchangeOrNull();
    }

    private PeerItemExchangeOperation() {
    }

    /** 登记入站操作；必须在 {@code PeerService} 启动前调用。 */
    public static void register(ServiceLookup lookup, String expectedToken) {
        for (Map.Entry<String, PeerCallHandler> entry : bind(lookup, expectedToken).entrySet()) {
            PeerOperations.register(entry.getKey(), entry.getValue());
        }
    }

    static Map<String, PeerCallHandler> bind(ServiceLookup lookup, String expectedToken) {
        return bind(lookup, expectedToken, UserItemWriteGate.DEFAULT);
    }

    /** 用例入口：注入写闸门，避免依赖 UserService / Actor / 归属运行时。 */
    static Map<String, PeerCallHandler> bind(ServiceLookup lookup, String expectedToken,
                                             UserItemWriteGate gate) {
        String token = expectedToken == null ? "" : expectedToken.trim();
        Map<String, PeerCallHandler> handlers = PeerBindings.bind(UserItemExchangeContract.class,
                new ExchangeService(lookup, gate), UserItemCalls.exchangeCodecs());
        if (token.isEmpty()) {
            return handlers;
        }
        Map<String, PeerCallHandler> guarded = new LinkedHashMap<>();
        for (Map.Entry<String, PeerCallHandler> entry : handlers.entrySet()) {
            PeerCallHandler delegate = entry.getValue();
            guarded.put(entry.getKey(), call -> {
                if (!token.equals(call.contextOrEmpty("token"))) {
                    throw new PeerCallRejectedException("BAD_TOKEN",
                            "口令不匹配：" + entry.getKey() + " 只接受配置里 token 一致的对端");
                }
                return delegate.handle(call);
            });
        }
        return guarded;
    }

    static final class ExchangeService implements UserItemExchangeContract {

        private final ServiceLookup lookup;

        private final UserItemWriteGate gate;

        ExchangeService(ServiceLookup lookup, UserItemWriteGate gate) {
            this.lookup = lookup;
            this.gate = gate;
        }

        @Override
        public ItemExchangeReply exchange(ItemExchangeRequest request) {
            Validated validated = validate(request);
            UserItemExchangeService service = lookup == null ? null : lookup.exchangeOrNull();
            if (service == null) {
                throw new PeerCallRejectedException("ITEM_SERVICE_NOT_AVAILABLE",
                        "本进程未装配兑换服务（需要物品库、物品定义与命令记录），无法执行兑换；"
                                + "不要把它当成「余额不足」或「没有执行」");
            }

            ItemExchangeResult result;
            try {
                result = gate.call(request.userId(), () -> service.exchange(request.userId(),
                        request.exchangeId(), validated.deduct(), validated.grant()));
            } catch (ItemWriteRejectedException e) {
                return reply(request, ItemExchangeReply.OUTCOME_REJECTED, e.reason(), null,
                        e.getMessage());
            } catch (ItemCommandConflictException e) {
                String deduct = e.commandId().endsWith(UserItemExchangeService.DEDUCT_SUFFIX)
                        ? ItemExchangeReply.RESULT_COMMAND_CONFLICT : null;
                String grant = e.commandId().endsWith(UserItemExchangeService.GRANT_SUFFIX)
                        ? ItemExchangeReply.RESULT_COMMAND_CONFLICT : null;
                return reply(request, ItemExchangeReply.OUTCOME_CONFLICT, deduct, grant,
                        e.getMessage());
            } catch (UserItemExchangeService.RecoveryException e) {
                // 旧记录无法证明发放意图，或 :g 在而 :d 缺失：自动重做可能重复扣/错发。
                return reply(request, ItemExchangeReply.OUTCOME_NEEDS_RECONCILE, null, null,
                        e.getMessage());
            }
            // 不再把服务层的 IllegalArgumentException / ArithmeticException 在这里折成
            // 「参数错误、未写入」：它们也可能在扣减成功之后（例如摘要/合并/存储状态异常）
            // 抛出。除上面已明确分类的冲突与恢复异常外，让框架按 FAILED = 结果未知处理，
            // 调用方按原 exchangeId 重试或对账。请求形态已在 validate 中提前校验。

            String deductResult = result.deduct() == null ? null : result.deduct().name();
            String grantResult = result.grant() == null ? null : result.grant().name();
            return switch (result.outcome()) {
                case COMPLETE -> reply(request, ItemExchangeReply.OUTCOME_COMPLETE,
                        deductResult, grantResult, "");
                case REJECTED -> reply(request, ItemExchangeReply.OUTCOME_REJECTED,
                        deductResult, grantResult, describe(result, request));
                case NOT_ENOUGH -> reply(request, ItemExchangeReply.OUTCOME_NOT_ENOUGH,
                        deductResult, grantResult, describe(result, request));
                case DEDUCTED_ONLY -> reply(request, ItemExchangeReply.OUTCOME_DEDUCTED_ONLY,
                        deductResult, grantResult,
                        "兑换单 " + request.exchangeId() + " 的扣减已生效、发放未完成："
                                + "必须按同一 exchangeId 重试补发，不会重复扣减；"
                                + "不得换新单号重新提交。发放结果=" + grantResult
                                + (result.grant() == null ? "" : "（" + describeGrant(result.grant()) + "）"));
            };
        }

        private static Validated validate(ItemExchangeRequest request) {
            if (request == null) {
                throw new PeerCallRejectedException("BAD_REQUEST", "缺少兑换请求");
            }
            if (request.userId() <= 0) {
                throw new PeerCallRejectedException("BAD_REQUEST",
                        "userId 必须为正：" + request.userId());
            }
            List<Item> deduct = toItems(request.deduct(), "扣减");
            List<Item> grant = toItems(request.grant(), "发放");
            try {
                // 在进入用户串行上下文之前验证单号；62 字符上限来自两个命令后缀。
                UserItemExchangeService.deductCommandId(request.exchangeId());
                UserItemExchangeService.grantCommandId(request.exchangeId());
            } catch (IllegalArgumentException e) {
                throw new PeerCallRejectedException("BAD_REQUEST", e.getMessage());
            }
            return new Validated(deduct, grant);
        }

        private static List<Item> toItems(List<ItemExchangeRequest.Row> rows, String side) {
            if (rows == null || rows.isEmpty()) {
                throw new PeerCallRejectedException("BAD_REQUEST", "兑换的" + side + "清单至少要有一项");
            }
            if (rows.size() > ItemExchangeRequest.MAX_ITEMS) {
                throw new PeerCallRejectedException("BAD_REQUEST", "兑换的" + side + "项数 "
                        + rows.size() + " 超过上限 " + ItemExchangeRequest.MAX_ITEMS);
            }
            List<Item> items = new ArrayList<>(rows.size());
            for (ItemExchangeRequest.Row row : rows) {
                if (row == null) {
                    throw new PeerCallRejectedException("BAD_REQUEST", "兑换的" + side + "项里有 null");
                }
                ItemType type = parseType(row.type());
                if (row.defineId() <= 0) {
                    throw new PeerCallRejectedException("BAD_REQUEST",
                            side + "物品 defineId 必须为正：" + row.defineId());
                }
                if (row.amount() <= 0) {
                    throw new PeerCallRejectedException("BAD_REQUEST",
                            side + "数量必须为正：" + row.amount() + "；方向由清单 deduct/grant 决定");
                }
                items.add(Item.of(type, row.defineId(), row.amount()));
            }
            return items;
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

        private static ItemExchangeReply reply(ItemExchangeRequest request, String outcome,
                                                String deductResult, String grantResult,
                                                String message) {
            return new ItemExchangeReply(request.exchangeId(), outcome, deductResult, grantResult,
                    message == null ? "" : message);
        }

        private static String describe(ItemExchangeResult result, ItemExchangeRequest request) {
            if (result.outcome() == ItemExchangeResult.Outcome.NOT_ENOUGH) {
                return "持有不足，扣减未成功；生产快照仓储不会留下半批，发放未执行："
                        + summarize(request.deduct());
            }
            ItemResult failed = result.grant() != null && !result.grant().isSuccess()
                    ? result.grant() : result.deduct();
            if (failed == null || failed.isSuccess()) {
                return "兑换被拒绝";
            }
            return describeGrant(failed) + "：" + (result.grant() == null
                    ? summarize(request.deduct()) : summarize(request.grant()));
        }

        private static String describeGrant(ItemResult result) {
            return switch (result) {
                case DEFINE_NOT_EXIST -> "物品定义不存在";
                case DEFINE_DISABLED -> "物品定义已下架";
                case EXCEED_LIMIT -> "超出持有上限";
                case NOT_ENOUGH -> "持有不足";
                case PARAM_ERROR -> "参数非法";
                case SUCCESS -> "成功";
            };
        }

        private static String summarize(List<ItemExchangeRequest.Row> rows) {
            StringBuilder text = new StringBuilder();
            for (ItemExchangeRequest.Row row : rows) {
                if (text.length() > 0) {
                    text.append(", ");
                }
                text.append(row.type()).append(':').append(row.defineId())
                        .append('x').append(row.amount());
            }
            return text.toString();
        }

        private record Validated(List<Item> deduct, List<Item> grant) {
        }
    }
}
