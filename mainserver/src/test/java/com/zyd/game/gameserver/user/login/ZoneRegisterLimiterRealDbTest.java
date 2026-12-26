package com.zyd.game.gameserver.user.login;

import com.zyd.game.jdbc.DriverManagerDataSource;
import com.zyd.game.jdbc.Jdbc;
import org.junit.AfterClass;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.Assert.*;

/**
 * {@link ZoneRegisterLimiter} 对<b>真实 MySQL</b> 的行为：
 * 并发不超发、失败释放、重试/超时接管不重扣、确认后删除角色再注册占新名额。
 *
 * <h2>怎么跑（缺省跳过）</h2>
 * {@code -Dplatform.db.properties=<仓库外的 properties>}。用例创建/清空
 * {@code platform_test_register} 库（夹具 {@code db/test-fixtures/100-platform_test_register.fixture.sql}），
 * 不碰 {@code resource} 库。
 */
public class ZoneRegisterLimiterRealDbTest {

    private static final String PROPERTY = "platform.db.properties";
    private static final String FIXTURE_DB = "platform_test_register";
    private static final String FIXTURE_SCRIPT = "100-platform_test_register.fixture.sql";
    private static final AtomicLong NOW = new AtomicLong(1_000_000L);
    private static Jdbc jdbc;
    private static ZoneRegisterLimiter limiter;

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
        String dbUrl = withDatabase(baseUrl, FIXTURE_DB);
        jdbc = new Jdbc(new DriverManagerDataSource(dbUrl, user, password));
        limiter = new ZoneRegisterLimiter(jdbc, NOW::get, ZoneRegisterLimiter.RESERVATION_TTL_MS);
    }

    @AfterClass
    public static void tearDown() {
        if (jdbc != null) {
            try {
                jdbc.update("DELETE FROM zone_register_reservation");
                jdbc.update("DELETE FROM zone_register_counter");
            } catch (RuntimeException ignored) {
                // 清理失败不覆盖断言结果
            }
        }
    }

    private static void prepareFixtureDatabase(String baseUrl, String user, String password) {
        Path script = fixtureScript();
        String raw;
        try {
            raw = Files.readString(script, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("读不了夹具脚本：" + script, e);
        }
        List<String> statements = new ArrayList<>();
        for (String piece : raw.split(";")) {
            String sql = stripComments(piece);
            if (!sql.isEmpty()) {
                statements.add(sql);
            }
        }
        List<String> createDb = new ArrayList<>();
        List<String> rest = new ArrayList<>();
        for (String sql : statements) {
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
        NOW.set(1_000_000L);
        jdbc.update("DELETE FROM zone_register_reservation");
        jdbc.update("DELETE FROM zone_register_counter");
    }

    @Test
    public void reservesUntilLimitThenRejectsWithoutLeavingPendingRow() {
        ZoneRegisterLimiter.Reservation first = limiter.reserve(1, 501, 101, 2).orElseThrow();
        assertNotNull(first.token());
        assertEquals(1L, limiter.currentCount(501));
        assertTrue(limiter.confirm(first));

        ZoneRegisterLimiter.Reservation second = limiter.reserve(2, 501, 101, 2).orElseThrow();
        assertEquals(2L, limiter.currentCount(501));
        assertTrue(limiter.confirm(second));

        assertTrue("达到上限必须拒绝", limiter.reserve(3, 501, 101, 2).isEmpty());
        assertEquals("被拒绝的尝试不能留下计数或 PENDING 行", 2L, limiter.currentCount(501));
        assertEquals(0, jdbc.query("SELECT AccountId FROM zone_register_reservation WHERE AccountId = 3",
                rs -> Integer.valueOf(rs.getInt(1))).size());
    }

    @Test
    public void releaseRestoresSlotOnlyForUnconfirmedReservation() {
        ZoneRegisterLimiter.Reservation reservation = limiter.reserve(10, 502, 101, 1).orElseThrow();
        assertEquals(1L, limiter.currentCount(502));
        assertTrue(limiter.release(reservation));
        assertEquals("失败释放必须回退名额", 0L, limiter.currentCount(502));
        assertFalse("已释放的预留不能重复释放", limiter.release(reservation));

        ZoneRegisterLimiter.Reservation next = limiter.reserve(11, 502, 101, 1).orElseThrow();
        assertTrue(limiter.confirm(next));
        assertFalse("CONFIRMED 不允许 release 回退计数", limiter.release(next));
        assertEquals(1L, limiter.currentCount(502));
    }

    @Test
    public void concurrentDistinctAccountsNeverOversell() throws Exception {
        final int limit = 10;
        final int threads = 8;
        final int attemptsPerThread = 20;
        final AtomicInteger reserved = new AtomicInteger();
        final AtomicInteger errors = new AtomicInteger();
        final CountDownLatch start = new CountDownLatch(1);
        Thread[] workers = new Thread[threads];
        for (int t = 0; t < threads; t++) {
            final int threadIndex = t;
            workers[t] = new Thread(() -> {
                try {
                    start.await();
                    for (int i = 0; i < attemptsPerThread; i++) {
                        long accountId = 10_000L + threadIndex * 1_000L + i;
                        if (limiter.reserve(accountId, 503, 101, limit).isPresent()) {
                            reserved.incrementAndGet();
                        }
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    errors.incrementAndGet();
                } catch (RuntimeException e) {
                    errors.incrementAndGet();
                }
            }, "register-limit-" + t);
            workers[t].start();
        }
        start.countDown();
        for (Thread worker : workers) {
            worker.join(60_000L);
            assertFalse("并发线程必须在超时内结束", worker.isAlive());
        }

        assertEquals("并发过程中不能出现意外异常", 0, errors.get());
        assertEquals("成功预留数必须恰好等于上限", limit, reserved.get());
        assertEquals("累计计数必须恰好等于上限", (long) limit, limiter.currentCount(503));
    }

    @Test
    public void staleUnconfirmedReservationIsTakenOverWithoutDoubleCounting() {
        ZoneRegisterLimiter.Reservation original = limiter.reserve(20, 504, 101, 1).orElseThrow();
        assertEquals(1L, limiter.currentCount(504));

        NOW.addAndGet(ZoneRegisterLimiter.RESERVATION_TTL_MS + 1L);
        // 进程崩溃后同账号重试：计数已包含该名额，接管不能再加一次（max=1 时否则会被误判满员）。
        ZoneRegisterLimiter.Reservation takeover = limiter.reserve(20, 504, 101, 1).orElseThrow();
        assertFalse("接管必须换新令牌", original.token().equals(takeover.token()));
        assertEquals(1L, limiter.currentCount(504));

        // 旧令牌不能确认/释放新预留。
        assertFalse(limiter.confirm(original));
        assertFalse(limiter.release(original));
        assertEquals(1L, limiter.currentCount(504));
        assertTrue(limiter.confirm(takeover));
    }

    @Test
    public void recreateAfterConfirmedRoleConsumesAnotherHistoricalSlot() {
        ZoneRegisterLimiter.Reservation first = limiter.reserve(30, 505, 101, 2).orElseThrow();
        assertTrue(limiter.confirm(first));
        assertEquals(1L, limiter.currentCount(505));

        // 角色被删除后再次新建：幂等键从 CONFIRMED 复位并重新占用一个历史名额。
        ZoneRegisterLimiter.Reservation recreated = limiter.reserve(30, 505, 101, 2).orElseThrow();
        assertTrue(limiter.confirm(recreated));
        assertEquals(2L, limiter.currentCount(505));
        assertTrue("累计名额已满时再次新建应拒绝", limiter.reserve(30, 505, 101, 2).isEmpty());
        assertEquals(2L, limiter.currentCount(505));
    }

    @Test
    public void freshInProgressReservationBlocksConcurrentRetry() {
        ZoneRegisterLimiter.Reservation reservation = limiter.reserve(40, 506, 101, 2).orElseThrow();
        try {
            limiter.reserve(40, 506, 101, 2);
            fail("同账号同单元未完成的预留必须拒绝并发重试，避免双扣");
        } catch (ZoneRegisterLimiter.InProgressException expected) {
            assertTrue(expected.getMessage().contains("accountId=40"));
        }
        assertEquals(1L, limiter.currentCount(506));
        assertTrue(limiter.release(reservation));
        assertEquals(0L, limiter.currentCount(506));
    }
}
