package com.zyd.game.rpc.peer.contract;

import java.util.Map;

import com.zyd.game.rpc.peer.PeerCallClient;
import com.zyd.game.rpc.peer.PeerCallRejectedException;
import com.zyd.game.rpc.peer.PeerCallReply;
import com.zyd.game.rpc.peer.PeerStatus;

/**
 * <b>远端 stub 的唯一调用入口</b>：发一次调用，把「不是成功」的结论转成异常，成功时把负载交回来。
 *
 * <p><b>为什么要有这一层</b>：契约的远端实现（{@code XxxRemote implements Xxx}）只该关心
 * 「怎么编码参数、怎么解返回值」。如果每个 stub 都自己判 {@code status}，迟早有一处把
 * {@code UNSUPPORTED} 当成成功（那会让调用方拿一个空负载继续算），或者把三种失败折成一种
 * （于是「补部署」「改代码」「看对端日志」变成同一句告警）。
 *
 * <p><b>两种失败分开抛</b>：
 * <ul>
 *   <li>{@code REJECTED} → {@link PeerCallRejectedException}（带原因码与回填元信息，业务结论）；</li>
 *   <li>其余非 {@code OK} → {@link PeerRemoteException}（部署缺件 / 请求不合法 / 对端异常）；</li>
 *   <li>传输故障（连不上、超时）不在这里处理 —— {@link PeerCallClient} 原样抛
 *       {@code StatusRuntimeException}。</li>
 * </ul>
 *
 * <p><b>并发</b>：无状态；{@link PeerCallClient} 本身线程安全。
 */
public final class PeerCalls {

    private PeerCalls() {
    }

    /**
     * 发一次调用并返回成功时的负载。
     *
     * @param client    已连接的客户端
     * @param operation 操作名（由 {@link PeerContracts#operationOf} 生成）
     * @param context   上下文（可为 {@code null}）
     * @param payload   请求负载（可为 {@code null}，视为空）
     * @return 成功时的返回负载（可能为空数组）
     * @throws PeerCallRejectedException 对端按业务规则拒绝（带原因码）
     * @throws PeerRemoteException       其它失败结论
     * @throws io.grpc.StatusRuntimeException 传输故障（没拿到结论）
     */
    public static byte[] call(PeerCallClient client, String operation, Map<String, String> context,
                              byte[] payload) {
        PeerCallReply reply = client.call(operation, context == null ? Map.of() : context,
                payload == null ? new byte[0] : payload);
        if (reply.status() == PeerStatus.OK) {
            return reply.payload();
        }
        if (reply.status() == PeerStatus.REJECTED) {
            throw new PeerCallRejectedException(reply.reason(), reply.message(), reply.context());
        }
        throw new PeerRemoteException(reply.status(), reply.reason(), reply.message());
    }
}
