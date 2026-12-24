package com.zyd.game.gameserver.peer;

import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

import com.zyd.game.gameserver.user.settlement.SettlementService;
import com.zyd.game.rpc.peer.PeerCallHandler;
import com.zyd.game.rpc.peer.PeerCallRejectedException;
import com.zyd.game.rpc.peer.contract.PeerBindings;
import com.zyd.game.rpc.settlement.SettlementApplyReply;
import com.zyd.game.rpc.settlement.SettlementApplyRequest;
import com.zyd.game.rpc.settlement.SettlementCalls;
import com.zyd.game.rpc.settlement.SettlementContract;

/**
 * <b>入站操作 {@code user.settlement.apply}：跨服结算回源入账</b>（P3）。
 *
 * <h2>它做什么</h2>
 * 校验请求形态 → 取结算服务 → 交给 {@link SettlementService}（幂等入账）→ 返回三态结论。
 * 它<b>不</b>判断对局输赢（那是跨服房间的事）、不写对局状态。
 *
 * <h2>幂等</h2>
 * 同一 {@code (roundId, userId)} 重复调用只会入账一次，之后返回 {@code DUPLICATE}
 * （<b>正常结果</b>，不是错误）。重投、切主后的重复投递、RPC 超时重试都靠它收敛。
 *
 * <h2>失败语义</h2>
 * <ul>
 *   <li>请求非法 → {@code REJECTED/BAD_REQUEST}（改请求，不要原样重试）；</li>
 *   <li>本进程没装配结算服务 → 抛 {@code SETTLEMENT_SERVICE_NOT_AVAILABLE}
 *       （部署故障，不是业务拒绝：折成 REJECTED 会让跨服把它归档成「这局算过了」）；</li>
 *   <li>存储异常 → 原样抛出（框架折成 {@code FAILED}）：调用方按<b>原幂等键</b>重查 / 重试，不要换键。</li>
 * </ul>
 *
 * <p><b>并发</b>：处理器会被不同 lane 并发调用；实现只依赖线程安全的服务与记录口。
 */
public final class PeerSettlementApplyOperation {

    /** 操作名：与契约推导出来的名字一致（见 {@link SettlementCalls#OPERATION_APPLY}）。 */
    public static final String OPERATION = SettlementCalls.OPERATION_APPLY;

    /** 结算服务取值器；返回 {@code null} 表示本进程没有装配。 */
    public interface ServiceLookup {
        SettlementService serviceOrNull();
    }

    private PeerSettlementApplyOperation() {
    }

    /**
     * 登记入站操作。<b>必须在 {@code PeerService} 启动之前调</b>。
     *
     * @param lookup 结算服务取值器（由组合根装配）
     */
    public static void register(ServiceLookup lookup) {
        for (Map.Entry<String, PeerCallHandler> entry : bind(lookup).entrySet()) {
            PeerOperations.register(entry.getKey(), entry.getValue());
        }
    }

    /** 绑定出处理器表（包内可见：用例要测而未装配分支，而不碰进程级的 {@code PeerOperations}）。 */
    static Map<String, PeerCallHandler> bind(ServiceLookup lookup) {
        return PeerBindings.bind(SettlementContract.class, request -> handle(lookup, request),
                SettlementCalls.codecs());
    }

    private static SettlementApplyReply handle(ServiceLookup lookup, SettlementApplyRequest request) {
        if (request == null) {
            return SettlementApplyReply.rejected("BAD_REQUEST");
        }
        SettlementService service = lookup == null ? null : lookup.serviceOrNull();
        if (service == null) {
            // 装配缺失是部署故障：不能回 REJECTED，否则跨服会把这局记成「已处理」而不再重试。
            throw new PeerCallRejectedException("SETTLEMENT_SERVICE_NOT_AVAILABLE",
                    "本进程未装配结算入账服务（需要物品库路由 + 用户计数），无法入账；"
                            + "不要把它当成「被业务拒绝」");
        }
        return service.apply(request);
    }
}
