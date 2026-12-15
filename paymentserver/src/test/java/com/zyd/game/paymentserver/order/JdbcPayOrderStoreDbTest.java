package com.zyd.game.paymentserver.order;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Properties;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.zyd.game.jdbc.DriverManagerDataSource;
import com.zyd.game.jdbc.Jdbc;

/**
 * {@code pay_order} 的真实库用例：唯一键判重、CAS 迁移、终态不可再推进、按状态计数。
 *
 * <h2>怎么跑（缺省跳过）</h2>
 * 按以下优先级读连接配置，前面的赢了就用它：
 * <ol>
 *   <li>{@code -Dplatform.db.properties=<仓库外的 properties>}（含 {@code url} / {@code user} / {@code password}）；</li>
 *   <li>{@code -Dplatform.db.config=<现成的 application.yml>}：直接读本仓库已有的配置
 *       （{@code gm/src/main/resources/application.yml}，或部署目录的 {@code conf/application.yml}），
 *       取 {@code gm.audit.jdbc.*} / {@code gm.params.jdbc.*} / {@code gm.config-tables.jdbc.*}
 *       里第一个 url 非空的块，支持 {@code ${ENV:默认值}} 占位符；</li>
 *   <li>都没给：默认读 {@code gm/src/main/resources/application.yml}（从模块目录或仓库根都能找到）。</li>
 * </ol>
 *
 * <p>用例把 URL 的库名换成 {@code platform_test_pay}，在测试库内增删行，<b>不碰</b>
 * {@code platform_pay}。
 */
class JdbcPayOrderStoreDbTest {

    private static final String PROPERTY = "platform.db.properties";

    /** 读现成配置文件：默认就是仓库里的 gm 配置（本机开发库）。 */
    private static final String CONFIG_PROPERTY = "platform.db.config";

    /** 与 server-rpc 的 TestDatabases 同一顺序：gm 的几块 jdbc 配置。 */
    private static final List<String> CONFIG_JDBC_PREFIXES = List.of("gm.audit.jdbc", "gm.params.jdbc",
            "gm.config-tables.jdbc", "gm.mail.jdbc");

    private Jdbc jdbc;
    private JdbcPayOrderStore store;

    @BeforeEach
    void setUp() throws Exception {
        Properties props = databaseProperties();
        Assumptions.assumeTrue(props != null, "没有可用的库连接配置，跳过真实库用例（见类注释）");
        String url = withDatabase(props.getProperty("url"), "platform_test_pay");
        if (url.startsWith("jdbc:mysql:") && !url.contains("permitMysqlScheme")) {
            url = url + (url.contains("?") ? "&" : "?") + "permitMysqlScheme=true";
        }
        // 测试库可能还没建：先用「不带库名」的连接建库（连到一个不存在的库会直接报 1049），
        // 再执行仓库里的幂等建表脚本（不依赖本机已有 platform_pay）。
        Jdbc server = new Jdbc(new DriverManagerDataSource(withDatabase(url, ""),
                props.getProperty("user"), props.getProperty("password")));
        server.update("CREATE DATABASE IF NOT EXISTS platform_test_pay DEFAULT CHARACTER SET utf8mb4");

        jdbc = new Jdbc(new DriverManagerDataSource(url, props.getProperty("user"),
                props.getProperty("password")));
        for (String statement : splitStatements(Files.readString(schemaScript(), StandardCharsets.UTF_8))) {
            jdbc.update(statement);
        }
        store = new JdbcPayOrderStore(jdbc);
    }

    /** 建表脚本：从模块目录或仓库根都能找到（两种跑法都不能静默跳过）。 */
    private static Path schemaScript() {
        for (Path candidate : List.of(Path.of("db/schema/14-platform_pay.schema.sql"),
                Path.of("../db/schema/14-platform_pay.schema.sql"))) {
            if (Files.isRegularFile(candidate.toAbsolutePath().normalize())) {
                return candidate;
            }
        }
        throw new IllegalStateException("找不到 db/schema/14-platform_pay.schema.sql（从 paymentserver/ 或仓库根运行）");
    }

    /** 按分号切语句，忽略 {@code --} 行注释与字符串字面量里的分号（脚本里有中文注释）。 */
    static List<String> splitStatements(String sql) {
        List<String> statements = new java.util.ArrayList<>();
        StringBuilder current = new StringBuilder();
        int i = 0;
        while (i < sql.length()) {
            char c = sql.charAt(i);
            if (c == '\'') {
                current.append(c);
                i++;
                while (i < sql.length()) {
                    char d = sql.charAt(i);
                    current.append(d);
                    i++;
                    if (d == '\'') {
                        break;
                    }
                }
                continue;
            }
            if (c == '-' && i + 1 < sql.length() && sql.charAt(i + 1) == '-') {
                while (i < sql.length() && sql.charAt(i) != '\n') {
                    i++;
                }
                continue;
            }
            if (c == ';') {
                String statement = current.toString().trim();
                if (!statement.isEmpty()) {
                    statements.add(statement);
                }
                current.setLength(0);
                i++;
                continue;
            }
            current.append(c);
            i++;
        }
        String last = current.toString().trim();
        if (!last.isEmpty()) {
            statements.add(last);
        }
        return statements;
    }

    /** 把 JDBC URL 的库名换掉，保留主机/端口/参数（与 server-rpc 的 TestDatabases 同一做法）。 */
    static String withDatabase(String url, String database) {
        int query = url.indexOf('?');
        String base = query < 0 ? url : url.substring(0, query);
        String suffix = query < 0 ? "" : url.substring(query);
        int scheme = base.indexOf("//");
        int slash = base.indexOf('/', scheme < 0 ? 0 : scheme + 2);
        if (slash < 0) {
            return base + "/" + database + suffix;
        }
        return base.substring(0, slash + 1) + database + suffix;
    }

    @AfterEach
    void tearDown() {
        if (jdbc != null) {
            jdbc.update("DELETE FROM pay_order");
            jdbc.update("DELETE FROM pay_callback_log");
        }
    }

    /**
     * 读连接配置：显式 properties → 显式配置文件 → 仓库里现成的 gm 配置。
     *
     * @return 含 {@code url/user/password} 的配置；读不到 url 时为 {@code null}（调用方跳过）
     */
    static Properties databaseProperties() throws IOException {
        String propertiesPath = System.getProperty(PROPERTY);
        if (propertiesPath != null && !propertiesPath.isBlank()) {
            Properties loaded = new Properties();
            try (InputStream in = Files.newInputStream(Path.of(propertiesPath))) {
                loaded.load(in);
            }
            return loaded.getProperty("url") == null || loaded.getProperty("url").isBlank() ? null : loaded;
        }
        String configPath = System.getProperty(CONFIG_PROPERTY);
        Path config = configPath == null || configPath.isBlank()
                ? firstExisting(Path.of("gm/src/main/resources/application.yml"),
                        Path.of("../gm/src/main/resources/application.yml"))
                : Path.of(configPath);
        if (config == null || !Files.isRegularFile(config)) {
            return null;
        }
        return fromConfigFile(config);
    }

    private static Path firstExisting(Path... candidates) {
        for (Path candidate : candidates) {
            if (Files.isRegularFile(candidate.toAbsolutePath().normalize())) {
                return candidate;
            }
        }
        return null;
    }

    /** 从现成的 Spring 配置（YAML）里取库连接（与 server-rpc 的 TestDatabases 同一口径）。 */
    private static Properties fromConfigFile(Path path) throws IOException {
        String text = Files.readString(path, StandardCharsets.UTF_8)
                .replaceAll("(?m)^(\\s*(?:-\\s+)?[^:#\\s][^:#]*:\\s*)(@[^@\\s]*@)\\s*$", "$1'$2'");
        Object root = new org.yaml.snakeyaml.Yaml().load(text);
        for (String prefix : CONFIG_JDBC_PREFIXES) {
            Object node = root;
            for (String key : prefix.split("\\.")) {
                node = node instanceof java.util.Map<?, ?> map ? map.get(key) : null;
            }
            if (!(node instanceof java.util.Map<?, ?> map)) {
                continue;
            }
            String url = resolvePlaceholder(stringOf(map.get("url")));
            if (url == null || url.isBlank()) {
                continue;
            }
            Properties result = new Properties();
            result.setProperty("url", url);
            result.setProperty("user", nullToEmpty(resolvePlaceholder(stringOf(map.get("username")))));
            result.setProperty("password", nullToEmpty(resolvePlaceholder(stringOf(map.get("password")))));
            return result;
        }
        return null;
    }

    private static String stringOf(Object value) {
        return value instanceof String text ? text : null;
    }

    /** 解析 {@code ${NAME:default}}（只认环境变量）；不是占位符时原样返回。 */
    static String resolvePlaceholder(String raw) {
        if (raw == null) {
            return null;
        }
        String text = raw.trim();
        if (!text.startsWith("${") || !text.endsWith("}")) {
            return text;
        }
        String body = text.substring(2, text.length() - 1);
        int colon = body.indexOf(':');
        String name = colon < 0 ? body : body.substring(0, colon);
        String fallback = colon < 0 ? "" : body.substring(colon + 1);
        String value = System.getenv(name);
        return value != null && !value.isBlank() ? value : fallback;
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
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

    @Test
    void countByStateTracksBacklog() {
        store.insertIfAbsent(order("ORD-1", 600, "currency:1:60"), null, 1_000L);
        store.insertIfAbsent(order("ORD-2", 600, "currency:1:60"), null, 1_000L);
        store.claimForDelivery("ORD-2", 2_000L);

        assertEquals(1L, store.countByState(PayOrderState.CREATED));
        assertEquals(1L, store.countByState(PayOrderState.DELIVERING));
        assertEquals(0L, store.countByState(PayOrderState.UNKNOWN));
    }
}
