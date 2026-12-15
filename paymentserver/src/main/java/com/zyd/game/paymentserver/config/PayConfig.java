package com.zyd.game.paymentserver.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

import com.zyd.game.jdbc.Jdbc;
import com.zyd.game.paymentserver.PayProperties;
import com.zyd.game.paymentserver.api.PayCallbackController;
import com.zyd.game.paymentserver.audit.JdbcPayCallbackLogStore;
import com.zyd.game.paymentserver.audit.PayCallbackLogStore;
import com.zyd.game.paymentserver.channel.HmacPayChannelVerifier;
import com.zyd.game.paymentserver.channel.PayChannelVerifier;
import com.zyd.game.paymentserver.deliver.DeliveryWorker;
import com.zyd.game.paymentserver.deliver.PayDeliverClient;
import com.zyd.game.paymentserver.deliver.PayMetrics;
import com.zyd.game.paymentserver.deliver.PeerPayDeliverClient;
import com.zyd.game.paymentserver.order.CallbackSettlement;
import com.zyd.game.paymentserver.order.JdbcPayOrderStore;
import com.zyd.game.paymentserver.order.PayOrderStore;
import com.zyd.game.paymentserver.reconcile.PayReconcileJob;

/**
 * 支付入口的组合根：连接、存储、渠道、发货、对账。
 *
 * <p><b>缺配置即启动失败</b>：没有订单库就落不了账；没有发货对端就无法发货（但回调仍应能落账，
 * 所以对端缺失只让发货端口变成「一律 UNKNOWN」而不是启动失败，见 {@code deliverClient}）。
 */
@Configuration
@EnableScheduling
public class PayConfig {

    @Bean
    public javax.sql.DataSource payDataSource(PayProperties properties) {
        PayProperties.Db db = properties.db();
        if (db == null || db.url() == null || db.url().isBlank()) {
            throw new IllegalStateException("缺少 pay.db.url：订单账本（platform_pay）是落账的唯一依据");
        }
        if (db.driver() != null && !db.driver().isBlank()) {
            try {
                Class.forName(db.driver());
            } catch (ClassNotFoundException e) {
                throw new IllegalStateException("订单库的 JDBC 驱动不存在：" + db.driver(), e);
            }
        }
        return new com.zyd.game.jdbc.DriverManagerDataSource(db.url(), db.user(), db.password());
    }

    @Bean
    public Jdbc payJdbc(javax.sql.DataSource payDataSource) {
        return new Jdbc(payDataSource);
    }

    @Bean
    public PayOrderStore payOrderStore(Jdbc payJdbc) {
        return new JdbcPayOrderStore(payJdbc);
    }

    @Bean
    public PayCallbackLogStore payCallbackLogStore(Jdbc payJdbc) {
        return new JdbcPayCallbackLogStore(payJdbc);
    }

    @Bean
    public CallbackSettlement callbackSettlement(PayOrderStore payOrderStore) {
        return new CallbackSettlement(payOrderStore);
    }

    /** 渠道标识 → 验签实现。未配置的渠道不在表里（回调 404，fail-closed）。 */
    @Bean
    public java.util.Map<String, PayChannelVerifier> payChannelVerifiers(PayProperties properties) {
        java.util.Map<String, PayChannelVerifier> verifiers = new java.util.HashMap<>();
        properties.channels().forEach((id, channel) -> {
            if (HmacPayChannelVerifier.CHANNEL.equals(id)) {
                verifiers.put(id, new HmacPayChannelVerifier(channel.secret(), channel.replayWindowSeconds()));
            }
            // 其它渠道：接入时在这里加实现（RSA2 / 证书链 / 各家 SDK 约定）。
        });
        return java.util.Map.copyOf(verifiers);
    }

    /**
     * 发货端口。
     *
     * <p>没配 {@code pay.deliver.peer} 时返回「一律 UNKNOWN」的实现：回调照常落账，
     * 订单停在 {@code CREATED/UNKNOWN} 等对端可用后由对账推进。
     */
    @Bean
    public PayDeliverClient payDeliverClient(PayProperties properties) {
        PayProperties.Deliver deliver = properties.deliver();
        if (deliver == null || deliver.peer() == null || deliver.peer().isBlank()) {
            return request -> new com.zyd.game.rpc.userpay.PayDeliverReply(request.commandId(),
                    com.zyd.game.rpc.userpay.PayDeliverReply.OUTCOME_UNKNOWN, "PEER_NOT_CONFIGURED",
                    "pay.deliver.peer 未配置");
        }
        int colon = deliver.peer().lastIndexOf(':');
        if (colon <= 0 || colon == deliver.peer().length() - 1) {
            throw new IllegalStateException("pay.deliver.peer 必须是 host:port，实际：" + deliver.peer());
        }
        String host = deliver.peer().substring(0, colon);
        int port = Integer.parseInt(deliver.peer().substring(colon + 1));
        return new PeerPayDeliverClient(host, port, deliver.deadlineMs(), deliver.token());
    }

    @Bean
    public PayMetrics payMetrics(io.micrometer.core.instrument.MeterRegistry registry) {
        return PayMetrics.of(registry);
    }

    @Bean
    public DeliveryWorker deliveryWorker(PayOrderStore payOrderStore, PayDeliverClient payDeliverClient,
                                         PayMetrics payMetrics, PayProperties properties) {
        return new DeliveryWorker(payOrderStore, payDeliverClient, payMetrics, properties.reconcile());
    }

    @Bean
    public PayReconcileJob payReconcileJob(DeliveryWorker deliveryWorker, PayOrderStore payOrderStore,
                                           PayMetrics payMetrics, PayProperties properties) {
        return new PayReconcileJob(deliveryWorker, payOrderStore, payMetrics, properties.reconcile());
    }

    @Bean
    public PayCallbackController payCallbackController(java.util.Map<String, PayChannelVerifier> verifiers,
                                                       CallbackSettlement settlement,
                                                       PayCallbackLogStore audit,
                                                       DeliveryWorker delivery,
                                                       PayOrderStore orders) {
        return new PayCallbackController(verifiers, settlement, audit, delivery, orders);
    }
}
