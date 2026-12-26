package com.zyd.game.gameserver.user.login;

import com.zyd.game.jdbc.DriverManagerDataSource;
import com.zyd.game.jdbc.Jdbc;
import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.Assert.*;

/**
 * {@link ZoneRegisterReconciler} 对<b>真实 MySQL</b> 的行为：合服累加、欠账补齐、
 * 超时残留清理、满员/差异只读报告与幂等重跑。
 *
 * <h2>怎么跑（缺省跳过）</h2>
 * {@code -Dplatform.db.properties=<仓库外的 properties>}。夹具
 * {@code db/test-fixtures/100-platform_test_register.fixture.sql} 建独立库
 * {@code platform_test_register}，不碰 {@code resource}。
 */
public class ZoneRegisterReconcilerRealDbTest {

    private static final String PROPERTY = "platform.db.properties";
    private static final String FIXTURE_DB = "platform_test_register";
    private static final String FIXTURE_SCRIPT = "100-platform_test_register.fixture.sql";
    private static final AtomicLong NOW = new AtomicLong(10_000_000L);
    private static Jdbc jdbc;

    @BeforeClass
    public static void openDb() throws Exception {
        String path = System.getProperty(PROPERTY);
        Assume.assumeTrue("未提供 -D" + PROPERTY + "，跳过真实库用例", path != null && !path.isBlank());
        Assume.assumeTrue("properties 文件不存在：" + path, Files.isRegularFile(Path.of(path)));
        Properties props = new Properties();
        try (InputStream in = Files.newInputStream(Path.of(path))) {
            props.load(in);
        }
        String baseUrl = props.getProperty("url");
        String user = props.getProperty("user");
        String password = props.getProperty("password", "");
        prepareFixtureDatabase(baseUrl, user, password);
        jdbc = new Jdbc(new DriverManagerDataSource(withDatabase(baseUrl, FIXTURE_DB), user, password));
    }

    private static ZoneRegisterReconciler reconciler() {
        return new ZoneRegisterReconciler(jdbc, NOW::get, ZoneRegisterReconciler.DEFAULT_STALE_RESERVATION_MS);
    }

    private static void insertCounter(int unitId, long count) {
        jdbc.update("INSERT INTO zone_register_counter(ZoneUnitId, RegisterCount, UpdatedAtMs) "
                        + "VALUES (?, ?, ?) ON DUPLICATE KEY UPDATE RegisterCount = VALUES(RegisterCount)",
                unitId, count, NOW.get());
    }

    private static long counter(int unitId) {
        return jdbc.queryLong("SELECT RegisterCount FROM zone_register_counter WHERE ZoneUnitId = ?",
                unitId).orElse(0L);
    }

    private static void insertMerge(String task, String when, String fromUnitIds, int toUnitId) {
        jdbc.update("INSERT INTO zonemergerecord(TaskIdentifier, RecordDateTime, FromZoneRIds, ToZoneRId) "
                + "VALUES (?, ?, ?, ?)", task, when, fromUnitIds, toUnitId);
    }

    private static void prepareFixtureDatabase(String baseUrl, String user, String password) {
        String raw;
        try {
            raw = Files.readString(fixtureScript(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("读不了夹具脚本", e);
        }
        List<String> createDb = new ArrayList<>();
        List<String> rest = new ArrayList<>();
        for (String piece : raw.split(";")) {
            String sql = stripComments(piece);
            if (sql.isEmpty()) {
                continue;
            }
            if (sql.toUpperCase(java.util.Locale.ROOT).startsWith("CREATE DATABASE")) {
                createDb.add(sql);
            } else {
                rest.add(sql);
            }
        }
        execute(baseUrl, user, password, createDb);
        execute(withDatabase(baseUrl, FIXTURE_DB), user, password, rest);
    }

    private static void execute(String url, String user, String password, List<String> statements) {
        try (Connection connection = DriverManager.getConnection(url, user, password);
             Statement statement = connection.createStatement()) {
            for (String sql : statements) {
                statement.execute(sql);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("夹具库准备失败：url=" + url, e);
        }
    }

    private static Path fixtureScript() {
        Path cwd = Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
        List<Path> candidates = List.of(
                cwd.resolve("db").resolve("test-fixtures").resolve(FIXTURE_SCRIPT),
                cwd.resolve("..").resolve("db").resolve("test-fixtures").resolve(FIXTURE_SCRIPT));
        for (Path candidate : candidates) {
            Path normalized = candidate.normalize();
            if (Files.isRegularFile(normalized)) {
                return normalized;
            }
        }
        throw new IllegalStateException("找不到夹具脚本 " + FIXTURE_SCRIPT + "，试过：" + candidates);
    }

    private static String stripComments(String raw) {
        StringBuilder builder = new StringBuilder();
        for (String line : raw.split("\\R")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("--")) {
                continue;
            }
            builder.append(line).append('\n');
        }
        return builder.toString().trim();
    }

    private static String withDatabase(String url, String database) {
        int slash = url.lastIndexOf('/');
        if (slash <= 0) {
            throw new IllegalStateException("JDBC URL 缺少库名位置：" + url);
        }
        int query = url.indexOf('?', slash);
        String suffix = query < 0 ? "" : url.substring(query);
        return url.substring(0, slash + 1) + database + suffix;
    }

    @Before
    public void resetTables() {
        NOW.set(10_000_000L);
        jdbc.update("DELETE FROM zone_register_reservation");
        jdbc.update("DELETE FROM zone_register_counter");
        jdbc.update("DELETE FROM zoneconfig");
        jdbc.update("DELETE FROM zoneunit");
        jdbc.update("DELETE FROM zonemergerecord");
    }

    @After
    public void cleanTables() {
        jdbc.update("DELETE FROM zone_register_reservation");
        jdbc.update("DELETE FROM zone_register_counter");
    }

    @Test
    public void foldsMergedUnitCountsIntoEffectiveTargetIdempotently() {
        insertCounter(601, 10);
        insertCounter(602, 20);
        insertMerge("merge-1", "2026-12-01 00:00:00", "601,602", 603);

        ZoneRegisterReconciler reconciler = reconciler();
        ZoneRegisterReconciler.Report plan = reconciler.reconcile(false);
        assertTrue(plan.hasActions());
        assertEquals(2, plan.diffs().size());
        assertTrue(plan.diffs().stream().allMatch(d -> ZoneRegisterReconciler.KIND_MERGE.equals(d.kind())));
        assertEquals("dry-run 不得改库", 10L, counter(601));
        assertEquals("dry-run 不得改库", 20L, counter(602));
        assertEquals("dry-run 不得改库", 0L, counter(603));

        ZoneRegisterReconciler.Report applied = reconciler.reconcile(true);
        assertTrue(applied.applied());
        assertEquals("目标单元应累加两个来源单元", 30L, counter(603));
        assertEquals("来源单元清零后删除行", 0L, counter(601));
        assertEquals("来源单元清零后删除行", 0L, counter(602));

        ZoneRegisterReconciler.Report second = reconciler.reconcile(true);
        assertFalse("合服累加必须幂等，重跑不再产生差异", second.hasActions());
        assertEquals(30L, counter(603));
    }

    @Test
    public void foldsMultiLevelMergesToFinalTarget() {
        insertCounter(701, 5);
        insertCounter(702, 7);
        insertMerge("merge-1", "2026-12-01 00:00:00", "701", 702);
        insertMerge("merge-2", "2026-12-02 00:00:00", "702", 703);

        reconciler().reconcile(true);

        assertEquals("A→B→C 的累计数必须落到最终单元 C", 12L, counter(703));
        assertEquals(0L, counter(701));
        assertEquals(0L, counter(702));
    }

    @Test
    public void raisesCounterToCountedReservationLowerBoundButNeverLowersIt() {
        jdbc.update("INSERT INTO zone_register_reservation"
                        + "(AccountId, ZoneUnitId, ZoneId, State, Token, ReservedAtMs, UpdatedAtMs) "
                        + "VALUES (1, 801, 101, 1, 'r1', ?, ?), (2, 801, 101, 2, 'r2', ?, ?)",
                NOW.get(), NOW.get(), NOW.get(), NOW.get());
        insertCounter(802, 9);
        jdbc.update("INSERT INTO zone_register_reservation"
                        + "(AccountId, ZoneUnitId, ZoneId, State, Token, ReservedAtMs, UpdatedAtMs) "
                        + "VALUES (3, 802, 101, 2, 'r3', ?, ?)",
                NOW.get(), NOW.get());

        ZoneRegisterReconciler reconciler = reconciler();
        ZoneRegisterReconciler.Report plan = reconciler.reconcile(false);
        assertEquals(1, plan.diffs().size());
        assertEquals(ZoneRegisterReconciler.KIND_UNDERCOUNT, plan.diffs().get(0).kind());
        assertEquals(801, plan.diffs().get(0).targetUnitId());
        assertEquals(0L, plan.diffs().get(0).before());
        assertEquals(2L, plan.diffs().get(0).after());

        reconciler.reconcile(true);
        assertEquals("缺行/欠账的单元上调到已计数预留下界", 2L, counter(801));
        assertEquals("已有计数高于下界时不得下调", 9L, counter(802));
    }

    @Test
    public void deletesStalePendingReservationButKeepsStaleReserved() {
        long now = NOW.get();
        jdbc.update("INSERT INTO zone_register_reservation"
                        + "(AccountId, ZoneUnitId, ZoneId, State, Token, ReservedAtMs, UpdatedAtMs) "
                        + "VALUES (11, 901, 101, 0, 'old-pending', ?, ?), "
                        + "(12, 901, 101, 1, 'old-reserved', ?, ?), "
                        + "(13, 901, 101, 0, 'fresh-pending', ?, ?)",
                now - 3_600_000L, now - 3_600_000L,
                now - 3_600_000L, now - 3_600_000L,
                now - 1_000L, now - 1_000L);

        ZoneRegisterReconciler.Report report = reconciler().reconcile(true);
        assertEquals(1L, report.stalePending());
        assertEquals(1L, report.stalePendingDeleted());
        assertEquals("超时 RESERVED 只报告不改动", 1L, report.staleReserved());
        Integer rows = jdbc.queryOne("SELECT COUNT(*) FROM zone_register_reservation",
                rs -> Integer.valueOf(rs.getInt(1))).orElse(-1);
        assertEquals("只删超时 PENDING，保留超时 RESERVED 与未超时 PENDING", 2, rows.intValue());
        Integer kept = jdbc.queryOne(
                "SELECT COUNT(*) FROM zone_register_reservation WHERE State = 1 AND Token = 'old-reserved'",
                rs -> Integer.valueOf(rs.getInt(1))).orElse(-1);
        assertEquals(1, kept.intValue());
    }

    @Test
    public void reportsFullZonesAndCurRegisterCountMismatchWithoutWritingCurColumn() {
        jdbc.update("INSERT INTO zoneunit(ZoneUnitId) VALUES (1001)");
        jdbc.update("INSERT INTO zoneconfig(ZoneId, ZoneUnitId, EnableLimitRegister, "
                + "CurRegisterCount, MaxRegisterCount) VALUES (1, 1001, 1, 0, 2), (2, 1001, 0, 0, 0)");
        insertCounter(1001, 2);

        ZoneRegisterReconciler.Report report = reconciler().reconcile(true);

        assertEquals(1, report.fullZones().size());
        assertTrue(report.fullZones().get(0).contains("zoneId=1"));
        assertTrue(report.fullZones().get(0).contains("registerCount=2"));
        assertTrue(report.notes().stream().anyMatch(note -> note.contains("CurRegisterCount=0")
                && note.contains("权威计数 2")));
        assertFalse("只读提示不得回写 zoneconfig.CurRegisterCount", report.hasActions());
        assertEquals("zoneconfig.CurRegisterCount 必须保持原值",
                0L, jdbc.queryLong("SELECT CurRegisterCount FROM zoneconfig WHERE ZoneId = 1").orElse(-1L));
    }
}
