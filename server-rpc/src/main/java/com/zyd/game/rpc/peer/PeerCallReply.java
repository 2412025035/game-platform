package com.zyd.game.rpc.peer;

import java.util.Map;

/**
 * 一次互调调用的结论（客户端侧）。
 *
 * @param status  结论（见 {@link PeerStatus}）
 * @param reason  {@link PeerStatus#REJECTED} 时的机器可读原因码（其它状态为空串）
 * @param payload 处理器返回的负载（非 {@code OK} 时为空数组）
 * @param message 人可读说明（失败时必填）
 * @param context 对端回填的元信息（例如版本、路由组；没有时为空表）
 */
public record PeerCallReply(PeerStatus status, String reason, byte[] payload, String message,
                            Map<String, String> context) {

    public PeerCallReply {
        status = status == null ? PeerStatus.FAILED : status;
        reason = reason == null ? "" : reason;
        payload = payload == null ? new byte[0] : payload;
        message = message == null ? "" : message;
        context = context == null ? Map.of() : Map.copyOf(context);
    }

    public boolean ok() {
        return status == PeerStatus.OK;
    }

    /** 取一个回填的元信息；不存在返回 {@code null}。 */
    public String context(String key) {
        return context.get(key);
    }
}
