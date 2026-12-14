package com.zyd.game.paymentserver.deliver;

import java.util.Map;

import com.zyd.game.rpc.peer.PeerCallClient;
import com.zyd.game.rpc.peer.PeerCallReply;
import com.zyd.game.rpc.userpay.PayDeliverCodec;
import com.zyd.game.rpc.userpay.PayDeliverReply;
import com.zyd.game.rpc.userpay.PayDeliverRequest;
import com.zyd.game.rpc.userpay.UserPayCalls;

/**
 * {@link PayDeliverClient} 的互调实现：经 {@code server-rpc} 契约请求用户所有者。
 *
 * <p><b>每次调用新建客户端、用完关闭</b>：与登录网关的出站调用一致。支付回调是低频动作，
 * 常驻连接换不到什么，却多一个「对端重启后连接失效」的状态要维护。
 *
 * <p><b>不重试</b>：重试由对账任务按原 commandId 做，且要受退避控制。
 * 在这里重试会把一次超时变成多次并发调用。
 *
 * <p><b>失败一律折成三态里的结论</b>：
 * <ul>
 *   <li>传输故障（连不上 / 超时）→ {@code UNKNOWN}（没拿到结论）；</li>
 *   <li>对端 {@code REJECTED}（如令牌不对）→ {@code REJECTED}（确定没执行）；</li>
 *   <li>对端 {@code UNSUPPORTED}（没部署）→ {@code UNKNOWN}（部署问题，补上后可重查）；</li>
 *   <li>对端 {@code FAILED}（处理器异常）→ {@code UNKNOWN}（可能已部分执行）。</li>
 * </ul>
 *
 * <p><b>并发</b>：无状态（每次调用自建客户端），可被并发使用。
 */
public final class PeerPayDeliverClient implements PayDeliverClient {

    private final String host;
    private final int port;
    private final long deadlineMs;
    private final String token;

    private final PayDeliverCodec codec = new PayDeliverCodec();

    /**
     * @param host       游戏服地址
     * @param port       互调端口
     * @param deadlineMs 单次调用超时（必须为正）
     * @param token      出站口令；空串 = 不带（对端配了口令时会拒绝）
     */
    public PeerPayDeliverClient(String host, int port, long deadlineMs, String token) {
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("host 不能为空");
        }
        if (port <= 0 || port > 65535) {
            throw new IllegalArgumentException("port 非法：" + port);
        }
        if (deadlineMs <= 0) {
            throw new IllegalArgumentException("deadlineMs 必须为正：" + deadlineMs);
        }
        this.host = host;
        this.port = port;
        this.deadlineMs = deadlineMs;
        this.token = token == null ? "" : token.trim();
    }

    @Override
    public PayDeliverReply deliver(PayDeliverRequest request) {
        byte[] payload = codec.encodeRequest(new Object[] {request});
        try (PeerCallClient client = PeerCallClient.connect(host, port, deadlineMs)) {
            Map<String, String> context = token.isEmpty() ? Map.of() : Map.of("token", token);
            PeerCallReply reply = client.call(UserPayCalls.OPERATION, context, payload);
            return switch (reply.status()) {
                case OK -> decode(reply.payload(), request.commandId());
                case REJECTED -> PayDeliverReply.rejected(request.commandId(), reasonOr(reply, "REJECTED"),
                        reply.message());
                case UNSUPPORTED -> unknown(request.commandId(), "UNSUPPORTED", reply.message());
                case INVALID_ARGUMENT -> PayDeliverReply.rejected(request.commandId(), "INVALID_ARGUMENT",
                        reply.message());
                case FAILED -> unknown(request.commandId(), "FAILED", reply.message());
            };
        } catch (RuntimeException e) {
            // 传输故障（UNAVAILABLE / DEADLINE_EXCEEDED）或对端协议错误：没拿到结论。
            return unknown(request.commandId(), "TRANSPORT", e.toString());
        }
    }

    private PayDeliverReply decode(byte[] payload, String commandId) {
        try {
            return (PayDeliverReply) codec.decodeReply(payload);
        } catch (IllegalArgumentException e) {
            return unknown(commandId, "BAD_REPLY", "应答格式非法（两端版本是否一致？）");
        }
    }

    private static PayDeliverReply unknown(String commandId, String resultCode, String message) {
        return new PayDeliverReply(commandId, PayDeliverReply.OUTCOME_UNKNOWN, resultCode,
                message == null ? "" : message);
    }

    private static String reasonOr(PeerCallReply reply, String fallback) {
        return reply.reason() == null || reply.reason().isBlank() ? fallback : reply.reason();
    }
}
