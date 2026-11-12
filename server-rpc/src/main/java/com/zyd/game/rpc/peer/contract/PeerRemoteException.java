package com.zyd.game.rpc.peer.contract;

import com.zyd.game.rpc.peer.PeerStatus;

/**
 * <b>远程调用拿到了「不是成功」的结论</b>：带协议层的状态与对端说明。
 *
 * <p><b>为什么与 {@code PeerCallRejectedException} 分开</b>：拒绝（{@code REJECTED}）是
 * <b>业务规则</b>给的结论，原因码可枚举、调用方可能据此改配置或直接拒绝业务；
 * 本异常覆盖的是另外三种 —— {@code UNSUPPORTED}（部署缺件 / 名字不对）、
 * {@code INVALID_ARGUMENT}（请求本身不合法）、{@code FAILED}（对端处理器抛异常）。
 * 它们的处置分别是「补部署」「改代码」「看对端日志」，与「拒绝」都不同。
 *
 * <p><b>为什么不带堆栈里的对端信息</b>：跨进程传堆栈既没用又可能泄漏内部结构 ——
 * 对端的堆栈留在它自己的日志里，这里只带类型与原因。
 *
 * <p><b>传输故障不在这里</b>：连不上 / 超时抛 {@code StatusRuntimeException}
 * （「没拿到结论」与「拿到了失败结论」在重试与告警上完全不同）。
 */
public final class PeerRemoteException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final PeerStatus status;

    private final String reason;

    /**
     * @param status  协议层状态（不会是 {@link PeerStatus#OK}）
     * @param reason  原因码（只有 {@code REJECTED} 才有，其它状态为空串）
     * @param message 对端给的人可读说明
     */
    public PeerRemoteException(PeerStatus status, String reason, String message) {
        super(status + (reason == null || reason.isBlank() ? "" : "(" + reason + ")")
                + (message == null || message.isBlank() ? "" : "：" + message));
        this.status = status;
        this.reason = reason == null ? "" : reason;
    }

    public PeerStatus status() {
        return status;
    }

    /** 原因码；非 {@code REJECTED} 时为空串。 */
    public String reason() {
        return reason;
    }
}
