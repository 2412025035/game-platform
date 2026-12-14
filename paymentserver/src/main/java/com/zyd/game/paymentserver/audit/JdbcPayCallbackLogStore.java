package com.zyd.game.paymentserver.audit;

import com.zyd.game.jdbc.Jdbc;

/**
 * {@code pay_callback_log} 的 JDBC 实现。
 *
 * <p><b>审计失败不改变回调结论</b>：订单已经落账/判重完成，审计只是证据；
 * 把审计异常抛回渠道会让渠道重推，而重推并不会让审计成功。
 * 实现里吞掉异常并交给调用方的日志出口（见 {@link #append}）。
 */
public final class JdbcPayCallbackLogStore implements PayCallbackLogStore {

    private final Jdbc jdbc;

    public JdbcPayCallbackLogStore(Jdbc jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void append(PayCallbackLog log) {
        try {
            jdbc.update("""
                    INSERT INTO pay_callback_log
                      (Channel, OrderId, ThirdOrderId, SignOk, Outcome, BodyDigest, ClientIp, ReceivedAtMs)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                    """, log.channel(), log.orderId(), log.thirdOrderId(), log.signOk() ? 1 : 0,
                    log.outcome().name(), log.bodyDigest(), log.clientIp(), log.receivedAtMs());
        } catch (RuntimeException e) {
            // 审计是证据，不是业务结果：不因它让渠道重推。
            java.util.logging.Logger.getLogger(JdbcPayCallbackLogStore.class.getName())
                    .warning("写 pay_callback_log 失败（不影响回调结论）：" + e);
        }
    }
}
