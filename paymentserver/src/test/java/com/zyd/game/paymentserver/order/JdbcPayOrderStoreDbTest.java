package com.zyd.game.paymentserver.order;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.zyd.game.jdbc.DriverManagerDataSource;
import com.zyd.game.jdbc.Jdbc;

/**
 * {@code pay_order} 的真实库用例：唯一键判重、CAS 迁移、终态不可再推进。
 *
 * <h2>怎么跑（缺省跳过）</h2>
 * {@code -Dplatform.db.properties=<仓库外的 properties>}（含 {@code url} / {@code user} / {@code password}）。
 * 用例把 URL 的库名换成 {@code platform_test_pay}，执行 {@code db/schema/14-platform_pay.schema.sql} 后
 * 在测试库内增删行，<b>不碰</b> {@code platform_pay}。
 */
class JdbcPayOrderStoreDbTest {

    private static final String PROPERTY = "platform.db.properties";

    private Jdbc jdbc;
    private JdbcPayOrderStore store;

    @BeforeEach
    void setUp() throws Exception {
        String path = System.getProperty(PROPERTY);
        Assumptions.assumeTrue(path != null && !path.isBlank(), "未提供 -D" + PROPERTY + "，跳过真实库用例");
        Properties props = new Properties();
        try (InputStream in = Files.newInputStream(Path.of(path))) {
            props.load(in);
        }
        String url = props.getProperty("url")
                .replaceFirst("(jdbc:mysql://[^/]+/)[^?]*", "$1platform_test_pay");
        if (url.startsWith("jdbc:mysql:") && !url.contains("permitMysqlScheme")) {
            url = url + (url.contains("?") ? "&" : "?") + "permitMysqlScheme=true";
        }
        DriverManagerDataSource dataSource = new DriverManagerDataSource(url, props.getProperty("user"),
                props.getProperty("password"));
        jdbc = new Jdbc(dataSource);
        jdbc.update("CREATE TABLE IF NOT EXISTS pay_order LIKE platform_pay.pay_order");
        jdbc.update("CREATE TABLE IF NOT EXISTS pay_callback_log LIKE platform_pay.pay_callback_log");
        store = new JdbcPayOrderStore(jdbc);
    }

    @AfterEach
    void tearDown() {
        if (jdbc != null) {
            jdbc.update("DELETE FROM pay_order");
            jdbc.update("DELETE FROM pay_callback_log");
        }
    }

    private static PayOrder order(String orderId, long amount, String items) {
        return new PayOrder(orderId, "T-" + orderId, 1001L, 18, "gem_pack_1", amount, "hmac", "INVENTORY",
                items, "d".repeat(64), "pay:" + orderId);
    }

    @Test
    void sameCallbackTensTimesLeavesOneRow() {
        for (int i = 0; i < 10; i++) {
            PayOrderStore.InsertResult result = store.insertIfAbsent(order("ORD-1", 600, "currency:1:60"), null, 1_000L + i);
            assertTrue(result == PayOrderStore.InsertResult.INSERTED || result == PayOrderStore.InsertResult.DUPLICATE);
        }
        assertEquals(1L, jdbc.queryLong("SELECT COUNT(*) FROM pay_order").orElse(-1));
    }

    @Test
    void sameOrderDifferentContentIsConflictAndDoesNotOverwrite() {
        store.insertIfAbsent(order("ORD-1", 600, "currency:1:60"), null, 1_000L);

        assertEquals(PayOrderStore.InsertResult.CONFLICT,
                store.insertIfAbsent(order("ORD-1", 600, "currency:1:999"), null, 2_000L));
        assertEquals("currency:1:60", store.find("ORD-1").orElseThrow().itemsText());
    }

    @Test
    void stateTransitionsAreCas() {
        store.insertIfAbsent(order("ORD-1", 600, "currency:1:60"), null, 1_000L);

        assertTrue(store.claimForDelivery("ORD-1", 2_000L));
        assertFalse(store.claimForDelivery("ORD-1", 2_001L), "已在 DELIVERING，不能再被第二个 worker 领走");
        assertTrue(store.markDelivered("ORD-1", "OK", 3_000L));
        assertFalse(store.markUnknown("ORD-1", "TIMEOUT", "", 4_000L), "终态不可再推进");
        assertEquals(PayOrderState.DELIVERED, store.find("ORD-1").orElseThrow().state());
    }

    @Test
    void unknownCanBeReclaimedPreservingCommandId() {
        store.insertIfAbsent(order("ORD-1", 600, "currency:1:60"), null, 1_000L);
        store.claimForDelivery("ORD-1", 2_000L);
        store.markUnknown("ORD-1", "TIMEOUT", "", 3_000L);

        assertTrue(store.claimForDelivery("ORD-1", 4_000L), "UNKNOWN 可被对账按原 commandId 重新领取");
        assertEquals("pay:ORD-1", store.find("ORD-1").orElseThrow().deliverCommandId());
        assertEquals(2, store.find("ORD-1").orElseThrow().retryCount());
    }

    @Test
    void channelAckIsWrittenOnce() {
        store.insertIfAbsent(order("ORD-1", 600, "currency:1:60"), null, 1_000L);
        store.markChannelAcked("ORD-1", 2_000L);
        store.markChannelAcked("ORD-1", 9_000L);

        assertEquals(2_000L, store.find("ORD-1").orElseThrow().channelAckAtMs());
    }
}
