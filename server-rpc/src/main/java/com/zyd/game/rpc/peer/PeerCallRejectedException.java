package com.zyd.game.rpc.peer;

/**
 * 处理器主动拒绝一次调用：<b>带一个机器可读的原因码</b>。
 *
 * <p><b>为什么要和「抛普通异常」分开</b>：两者在调用方那里的处置不同 ——
 * 「拒绝」是有明确原因的结论（例如版本不符、该服被排除），调用方可能据此改配置或直接拒绝业务；
 * 「异常」是没预料到的失败，通常要告警。折成一种，调用方就只能一律告警或一律忽略。
 *
 * <p><b>原因码由业务定</b>：协议层不认识具体值（那是各条链路的约定），只保证它原样回到调用方。
 */
public class PeerCallRejectedException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final String reason;

    private final java.util.Map<String, String> context;

    /**
     * @param reason  机器可读的原因码（例如 {@code VERSION_MISMATCH} / {@code NO_ROUTE}）
     * @param message 人可读说明
     */
    public PeerCallRejectedException(String reason, String message) {
        this(reason, message, java.util.Map.of());
    }

    /**
     * @param reason  机器可读的原因码
     * @param message 人可读说明
     * @param context 随拒绝一起回填给调用方的元信息（例如「服务端钉死的版本」——
     *                调用方要知道自己钉错了才有意义）
     */
    public PeerCallRejectedException(String reason, String message, java.util.Map<String, String> context) {
        super(message);
        if (reason == null || reason.isBlank()) {
            throw new IllegalArgumentException("拒绝必须带原因码：调用方据此决定动作，空原因等于没拒绝");
        }
        this.reason = reason;
        this.context = context == null ? java.util.Map.of() : java.util.Map.copyOf(context);
    }

    public String reason() {
        return reason;
    }

    /** 随拒绝回填的元信息（可能为空表）。 */
    public java.util.Map<String, String> context() {
        return context;
    }
}
