package com.zyd.game.misc.item.reconcile;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

import javax.sql.DataSource;

import org.junit.Assume;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.zyd.game.jdbc.DriverManagerDataSource;
import com.zyd.game.jdbc.Jdbc;
import com.zyd.game.misc.PlatformConfigFixture;

/**
 * {@link JdbcItemReconcileReader} 与 {@link ItemCrashWindowReconcileMain} 的真实 MySQL 端到端测试：
 * 用真实 DDL（{@code schema/20-user_z.schema.sql} + {@code schema/13-platform_gm.schema.sql}）建独立测试库，
 * 模拟对齐、崩溃窗口缺失、有流水无命令记录三种场景，验证只读对账与落盘退出码。
 */
public class JdbcItemReconcileReaderTest {

    private static final String GM_DB = "platform_test_reconcile_gm";
    private static final String ITEM_DB = "platform_test_reconcile_item";
    private static final String DIGEST = "c".repeat(64);

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private Jdbc gmJdbc;
    private Jdbc itemJdbc;
    private Properties baseProps;

    @Before
    public void setUp() {
        baseProps = loadBaseProperties();
        String url = baseProps.getProperty("url");
        String user = baseProps.getProperty("user");
        String password = baseProps.getProperty("password");
        DataSource adminDs = new DriverManagerDataSource(url, user, password);

        ensureSchema(adminDs, GM_DB, "13-platform_gm.schema.sql");
        ensureSchema(adminDs, ITEM_DB, "20-user_z.schema.sql");

        gmJdbc = new Jdbc(new DriverManagerDataSource(withDatabase(url, GM_DB), user, password));
        itemJdbc = new Jdbc(new DriverManagerDataSource(withDatabase(url, ITEM_DB), user, password));
        gmJdbc.update("DELETE FROM gm_item_command");
        itemJdbc.update("DELETE FROM user_item_command");
        itemJdbc.update("DELETE FROM user_item_ledger");
    }

    @Test
    public void detectsCrashWindowGapAndWritesReportFiles() throws IOException {
        long t1 = 1_700_000_010_000L;
        long t2 = 1_700_000_020_000L;
        long t3 = 1_700_000_030_000L;

        insertGm("cmd-ok", 1001L, "COMMITTED", "SUCCESS", t1);
        insertServerCmd("cmd-ok", 1001L, "SUCCESS", t1);

        insertGm("cmd-lost", 1002L, "COMMITTED", "SUCCESS", t2);
        // 故意不在游戏服落库：模拟 write-behind 崩溃窗口

        insertGm("cmd-half", 1003L, "COMMITTED", "SUCCESS", t3);
        // 故意只写流水、不写命令表：模拟半落库/命令表被过早清理
        itemJdbc.update("INSERT INTO user_item_ledger(CommandId, UserId, ItemType, DefineId, Delta,"
                        + " PayloadDigest, Reason, OccurredAtMs) VALUES(?, ?, ?, ?, ?, ?, ?, ?)",
                "cmd-half", 1003L, "currency", 1001, 50L, DIGEST, "GM_GRANT", t3);

        // 一条窗口之外的记录不应被捞出来
        insertGm("cmd-old", 1004L, "COMMITTED", "SUCCESS", t1 - 100_000L);

        Path gmPropsFile = writeProps("gm.properties", GM_DB);
        Path itemPropsFile = writeProps("item.properties", ITEM_DB);
        Path outDir = temp.newFolder("reconcile-out").toPath();

        ByteArrayOutputStream outBytes = new ByteArrayOutputStream();
        ByteArrayOutputStream errBytes = new ByteArrayOutputStream();
        int exitCode = ItemCrashWindowReconcileMain.run(
                new String[]{
                        "--gm-db=" + gmPropsFile,
                        "--item-db=" + itemPropsFile,
                        "--since-ms=" + (t1 - 1_000L),
                        "--until-ms=" + (t3 + 1_000L),
                        "--out=" + outDir
                },
                Clock.fixed(Instant.ofEpochMilli(t3 + 2_000L), ZoneOffset.UTC),
                new PrintStream(outBytes, true, StandardCharsets.UTF_8),
                new PrintStream(errBytes, true, StandardCharsets.UTF_8));

        assertEquals("发现缺失与异常时退出码应为 1，stderr=" + errBytes.toString(StandardCharsets.UTF_8), 1, exitCode);
        String tsv = Files.readString(outDir.resolve(ItemReconcileReportWriter.TSV_FILE), StandardCharsets.UTF_8);
        String summary = Files.readString(outDir.resolve(ItemReconcileReportWriter.SUMMARY_FILE), StandardCharsets.UTF_8);

        assertTrue("应包含对齐记录：" + tsv, tsv.contains("cmd-ok\tMATCHED\tfalse\tfalse"));
        assertTrue("应检出崩溃窗口缺失：" + tsv, tsv.contains("cmd-lost\tMISSING_ON_SERVER\ttrue\ttrue"));
        assertTrue("应检出半落库且禁止盲目重试：" + tsv,
                tsv.contains("cmd-half\tANOMALY_LEDGER_WITHOUT_COMMAND\ttrue\tfalse"));
        assertTrue("窗口外的旧记录不应混入：" + tsv, !tsv.contains("cmd-old"));
        assertTrue("摘要应统计 2 条需关注：" + summary, summary.contains("需关注条数: 2"));
    }

    @Test
    public void cleanWindowReturnsExitCodeZero() throws IOException {
        long t1 = 1_700_000_050_000L;
        insertGm("cmd-clean", 2001L, "COMMITTED", "SUCCESS", t1);
        insertServerCmd("cmd-clean", 2001L, "SUCCESS", t1);

        Path gmPropsFile = writeProps("gm-clean.properties", GM_DB);
        Path itemPropsFile = writeProps("item-clean.properties", ITEM_DB);
        Path outDir = temp.newFolder("reconcile-clean").toPath();

        ByteArrayOutputStream outBytes = new ByteArrayOutputStream();
        ByteArrayOutputStream errBytes = new ByteArrayOutputStream();
        int exitCode = ItemCrashWindowReconcileMain.run(
                new String[]{
                        "--gm-db=" + gmPropsFile,
                        "--item-db=" + itemPropsFile,
                        "--since-ms=" + (t1 - 1_000L),
                        "--until-ms=" + (t1 + 1_000L),
                        "--out=" + outDir
                },
                Clock.fixed(Instant.ofEpochMilli(t1 + 2_000L), ZoneOffset.UTC),
                new PrintStream(outBytes, true, StandardCharsets.UTF_8),
                new PrintStream(errBytes, true, StandardCharsets.UTF_8));

        assertEquals("全部对齐应返回 0，stderr=" + errBytes.toString(StandardCharsets.UTF_8), 0, exitCode);
        assertTrue(Files.isRegularFile(outDir.resolve(ItemReconcileReportWriter.TSV_FILE)));
    }

    private void insertGm(String id, long userId, String status, String resultCode, long ts) {
        gmJdbc.update("INSERT INTO gm_item_command(CommandId, Operator, UserId, Reason, ItemsText,"
                        + " PayloadDigest, Status, ResultCode, AttemptCount, CreatedAtMs, UpdatedAtMs, FinishedAtMs)"
                        + " VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                id, "ops", userId, "GM_GRANT", "currency:1001:50", DIGEST,
                status, resultCode, 1, ts, ts, ts);
    }

    private void insertServerCmd(String id, long userId, String result, long ts) {
        itemJdbc.update("INSERT INTO user_item_command(CommandId, UserId, PayloadDigest, Result, CreatedAtMs)"
                        + " VALUES(?, ?, ?, ?, ?)",
                id, userId, DIGEST, result, ts);
    }

    private Path writeProps(String fileName, String dbName) throws IOException {
        Path file = temp.newFile(fileName).toPath();
        String driver = baseProps.getProperty("driver", "org.mariadb.jdbc.Driver");
        String content = "url=" + withDatabase(baseProps.getProperty("url"), dbName) + "\n"
                + "user=" + baseProps.getProperty("user") + "\n"
                + "password=" + baseProps.getProperty("password") + "\n"
                + "driver=" + driver + "\n";
        Files.writeString(file, content, StandardCharsets.UTF_8);
        return file;
    }

    private static Properties loadBaseProperties() {
        String path = System.getProperty(PlatformConfigFixture.PROPERTY);
        if (path == null || path.isBlank()) {
            throw new IllegalStateException("未提供 -D" + PlatformConfigFixture.PROPERTY + "，真实库用例不再跳过；"
                    + "默认请通过 mvn test 运行（Surefire 会注入本机开发配置）");
        }
        if (!Files.isRegularFile(Path.of(path))) {
            throw new IllegalStateException("properties 文件不存在：" + path);
        }
        Properties props = new Properties();
        try (InputStream in = Files.newInputStream(Path.of(path))) {
            props.load(in);
        } catch (IOException e) {
            throw new IllegalStateException("读不了 properties：" + path, e);
        }
        String driver = props.getProperty("driver", "org.mariadb.jdbc.Driver");
        if (driver == null || driver.isBlank()) {
            driver = "org.mariadb.jdbc.Driver";
        }
        try {
            Class.forName(driver);
        } catch (ClassNotFoundException e) {
            throw new IllegalStateException("JDBC 驱动不在 classpath：" + driver, e);
        }
        return props;
    }

    private static String withDatabase(String url, String database) {
        int slash = url.lastIndexOf('/');
        int query = url.indexOf('?', slash);
        String suffix = query < 0 ? "" : url.substring(query);
        return url.substring(0, slash + 1) + database + suffix;
    }

    private static void ensureSchema(DataSource adminDs, String database, String scriptName) {
        Path script = locateScript(scriptName);
        String sqlText;
        try {
            sqlText = Files.readString(script, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("读不了建表脚本：" + script, e);
        }
        try (Connection conn = adminDs.getConnection(); Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE DATABASE IF NOT EXISTS `" + database
                    + "` DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin");
            stmt.execute("USE `" + database + "`");
            for (String sql : splitStatements(sqlText)) {
                if (sql.toUpperCase().startsWith("USE ")) {
                    continue;
                }
                stmt.execute(sql);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("建测试库失败：" + database, e);
        }
    }

    private static Path locateScript(String scriptName) {
        Path direct = Path.of("db", "schema", scriptName);
        if (Files.isRegularFile(direct)) {
            return direct;
        }
        Path parent = Path.of("..", "db", "schema", scriptName);
        if (Files.isRegularFile(parent)) {
            return parent;
        }
        throw new IllegalStateException("找不到建表脚本：" + scriptName);
    }

    private static List<String> splitStatements(String text) {
        StringBuilder cleaned = new StringBuilder();
        for (String line : text.split("\r?\n")) {
            String trimmed = line.trim();
            if (trimmed.startsWith("--") || trimmed.isEmpty()) {
                continue;
            }
            cleaned.append(line).append('\n');
        }
        List<String> statements = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean inQuote = false;
        for (int i = 0; i < cleaned.length(); i++) {
            char c = cleaned.charAt(i);
            if (c == '\'') {
                if (inQuote && i + 1 < cleaned.length() && cleaned.charAt(i + 1) == '\'') {
                    current.append("''");
                    i++;
                    continue;
                }
                inQuote = !inQuote;
                current.append(c);
            } else if (c == ';' && !inQuote) {
                String stmt = current.toString().trim();
                if (!stmt.isEmpty()) {
                    statements.add(stmt);
                }
                current.setLength(0);
            } else {
                current.append(c);
            }
        }
        String tail = current.toString().trim();
        if (!tail.isEmpty()) {
            statements.add(tail);
        }
        return statements;
    }
}
