package com.zyd.game.gm.audit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Properties;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import com.zaxxer.hikari.HikariDataSource;
import com.zyd.game.jdbc.Jdbc;
import com.zyd.game.jdbc.pool.HikariPools;

/**
 * 审计表的真实写入（连 MySQL / MariaDB）。
 *
 * <p><b>为什么这条必须连真库</b>：SQL 的列序、参数类型、以及「VARCHAR 超长会不会被拒」
 * 只有数据库能回答。用假库（H2 之类）测到这里会得到一个偏乐观的结论 ——
 * 生产上跑的是 MySQL 5.7，字符集与严格模式都不一样。
 *
 * <p><b>开启方式</b>：{@code -Dgm.db.properties=<仓库外的 properties>}，
 * 该文件指向已建好表的库（{@code platform_gm}，见 {@code db/schema/13-platform_gm.schema.sql}），
 * 键为 {@code url / user / password / driver}。缺省时整类跳过 ——
 * 否则没装库的机器上 {@code mvn install} 会红，而那不是代码问题。
 *
 * <p><b>为什么不清理测试数据</b>：审计表是「只增不改」的证据表。
 * 用例里删除自己写的行，等于给这张表开了一个应用层删除入口的示范；
 * 需要的清理由部署方按 {@code Idx_Time} 归档，不由测试代码做。
 */
class JdbcAuditStoreTest {

    private static final String PROPERTY = "gm.db.properties";

    private static HikariDataSource dataSource;
    private static JdbcAuditStore store;

    @BeforeAll
    static void openPool() throws Exception {
        Properties properties = loadProperties();
        dataSource = HikariPools.create(
                properties.getProperty("url"),
                properties.getProperty("user"),
                properties.getProperty("password"),
                properties.getProperty("driver"),
                null,
                "gm-audit-test");
        store = new JdbcAuditStore(new Jdbc(dataSource));
    }

    @AfterAll
    static void closePool() {
        if (dataSource != null) {
            dataSource.close();
        }
    }

    @Test
    void writesAccessAndDenialRows() {
        long now = System.currentTimeMillis();
        String marker = "junit-" + now;

        store.append(new AuditEntry(now, marker, "GET", "/api/gm/info", 200,
                AuditOutcome.OK, 12, "127.0.0.1", "junit", null));
        store.append(new AuditEntry(now + 1, AuditEntry.ANONYMOUS, "GET", "/api/gm/info", 401,
                AuditOutcome.UNAUTHENTICATED, 3, "127.0.0.1", "junit", null));

        long rows = new Jdbc(dataSource)
                .queryLong("SELECT COUNT(*) FROM gm_audit_log WHERE Operator = ? OR Operator = ?",
                        marker, AuditEntry.ANONYMOUS)
                .orElse(0L);
        // 匿名行会与历史数据混在一起，所以只断言「至少两条新增」而不是精确值。
        assertTrue(rows >= 2, "至少应写入两行（成功 + 拒绝），实际按 Operator 统计到 " + rows);
    }

    @Test
    void storesOverlongDetailAfterTruncation() {        // 构造期已截断到列宽；这里验的是「截断后的值真的能写进去」，
        // 也就是 detail 列宽与 AuditEntry.MAX_DETAIL 是否对齐。
        long now = System.currentTimeMillis();
        String marker = "junit-long-" + now;

        store.append(new AuditEntry(now, marker, "GET", "/api/gm/big", 500,
                AuditOutcome.SERVER_ERROR, 5, "127.0.0.1", "u".repeat(400), "d".repeat(2000)));

        String stored = new Jdbc(dataSource)
                .queryString("SELECT Detail FROM gm_audit_log WHERE Operator = ?", marker)
                .orElse(null);
        assertEquals(AuditEntry.MAX_DETAIL, stored == null ? -1 : stored.length(),
                "落库的 detail 长度应等于列宽上限（截断生效）");
    }

    @Test
    void findsRowsByOperatorNewestFirst() {
        long base = System.currentTimeMillis();
        String marker = "junit-find-" + base;
        store.append(new AuditEntry(base, marker, "GET", "/api/a", 200, AuditOutcome.OK, 1, "1.1.1.1", "junit", null));
        store.append(new AuditEntry(base + 1, marker, "GET", "/api/b", 403, AuditOutcome.FORBIDDEN, 2, "1.1.1.1", "junit", null));
        store.append(new AuditEntry(base + 2, marker, "GET", "/api/c", 401, AuditOutcome.UNAUTHENTICATED, 3, "1.1.1.1", "junit", null));

        AuditQuery pageOne = AuditQuery.of(marker, null, base - 1_000, base + 10_000, 2, 0);
        List<AuditEntry> first = store.find(pageOne);

        assertEquals(2, first.size(), "limit=2 时只能返回两行（多取的那一行要在存储层截掉）");
        assertEquals("/api/c", first.get(0).path(), "必须按 Id 倒序：新的在前");
        assertEquals("/api/b", first.get(1).path());

        AuditQuery pageTwo = AuditQuery.of(marker, null, base - 1_000, base + 10_000, 2, 2);
        List<AuditEntry> second = store.find(pageTwo);
        assertEquals(1, second.size());
        assertEquals("/api/a", second.get(0).path(), "翻到第二页应拿到最旧的那条");
    }

    @Test
    void filtersByOutcome() {
        long base = System.currentTimeMillis();
        String marker = "junit-outcome-" + base;
        store.append(new AuditEntry(base, marker, "GET", "/api/a", 200, AuditOutcome.OK, 1, "1.1.1.1", "junit", null));
        store.append(new AuditEntry(base + 1, marker, "GET", "/api/b", 403, AuditOutcome.FORBIDDEN, 1, "1.1.1.1", "junit", null));

        List<AuditEntry> forbidden = store.find(
                AuditQuery.of(marker, AuditOutcome.FORBIDDEN, base - 1_000, base + 10_000, 10, 0));

        assertEquals(1, forbidden.size());
        assertEquals(AuditOutcome.FORBIDDEN, forbidden.get(0).outcome());
    }

    private static Properties loadProperties() {
        String path = System.getProperty(PROPERTY);
        Assumptions.assumeTrue(path != null && !path.isBlank(),
                "未提供 -D" + PROPERTY + "，跳过真实库用例");
        Assumptions.assumeTrue(Files.isRegularFile(Path.of(path)), "properties 文件不存在：" + path);
        Properties properties = new Properties();
        try (InputStream in = Files.newInputStream(Path.of(path))) {
            properties.load(in);
        } catch (Exception e) {
            Assumptions.assumeTrue(false, "读不了 properties：" + path + " -> " + e);
        }
        Assumptions.assumeTrue(properties.getProperty("url") != null && !properties.getProperty("url").isBlank(),
                "properties 里没有 url");
        try {
            Class.forName(properties.getProperty("driver", "org.mariadb.jdbc.Driver"));
        } catch (Exception e) {
            Assumptions.assumeTrue(false, "JDBC 驱动不在 classpath -> " + e);
        }
        return properties;
    }
}
