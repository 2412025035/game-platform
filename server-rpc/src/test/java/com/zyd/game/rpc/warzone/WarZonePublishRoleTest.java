package com.zyd.game.rpc.warzone;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.function.Supplier;

import javax.sql.DataSource;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

import com.zyd.game.base.util.LogLevel;
import com.zyd.game.base.util.LogSink;
import com.zyd.game.misc.warzone.WarZoneRule;
import com.zyd.game.misc.warzone.WarZoneSnapshot;
import com.zyd.game.misc.warzone.publish.RuleLookup;
import com.zyd.game.misc.warzone.publish.WarZoneRuleSource;
import com.zyd.game.misc.zone.ZoneDirectorySnapshot;
import com.zyd.game.rpc.warzone.publish.LogSinkTickSink;
import com.zyd.game.rpc.warzone.publish.WarZonePublishRole;

/**
 * <b>发布角色的组合根端到端</b>（真实 MySQL，缺省跳过）：装配 → 首轮发布 → 查询 → 关闭。
 *
 * <p>为什么值得单独一组：{@code PeriodicPublishDriverTest} 证明「节拍不丢」，{@code JdbcWarZoneStoreTest}
 * 证明「SQL 语义对」，但两者都对<b>装配</b>一无所知 —— 依赖接错（例如把查询服务绑成写服务、
 * 启动顺序反了、关闭时漏停调度）在单元层完全看不出来，只会表现为「角色起来了但没发过版本」。
 */
public class WarZonePublishRoleTest {

    private static final long DAY = WarZoneFixtures.DAY;
    private static final long TICK_INTERVAL_MS = 50L;
    private static final long PUBLISH_TIMEOUT_MS = 15_000L;

    private static Properties properties;
    private static DataSource dataSource;

    private final List<String> createdPurposes = new ArrayList<>();

    @BeforeClass
    public static void openDatabase() {
        String path = System.getProperty("platform.db.properties");
        Assume.assumeTrue("未提供 -Dplatform.db.properties，跳过真实库用例", path != null && !path.isBlank());
        Assume.assumeTrue("properties 文件不存在：" + path, Files.isRegularFile(Path.of(path)));
        properties = new Properties();
        try (InputStream in = Files.newInputStream(Path.of(path))) {
            properties.load(in);
        } catch (IOException e) {
            Assume.assumeNoException("读不了 properties：" + path, e);
        }
        try {
            Class.forName(properties.getProperty("driver", "com.mysql.cj.jdbc.Driver"));
        } catch (ClassNotFoundException e) {
            Assume.assumeNoException("JDBC 驱动不在 classpath", e);
        }
        dataSource = new DriverManagerDataSource(properties);
    }

    @Before
    public void checkDatabase() throws SQLException {
        // 连不上就跳过（本机没起库时不该红）
        try (Connection ignored = dataSource.getConnection()) {
            // ok
        } catch (SQLException e) {
            Assume.assumeNoException("连不上数据库", e);
        }
    }

    @After
    public void cleanUp() throws SQLException {
        for (String purpose : createdPurposes) {
            try (Connection connection = dataSource.getConnection()) {
                for (String table : List.of("warzone_publication_zone", "warzone_publication_resource",
                        "warzone_publication", "warzone_revision")) {
                    try (PreparedStatement statement = connection.prepareStatement(
                            "DELETE FROM " + table + " WHERE Purpose = ?")) {
                        statement.setString(1, purpose);
                        statement.executeUpdate();
                    }
                }
            }
        }
        createdPurposes.clear();
    }

    @Test
    public void shouldPublishThroughTheWholeChainAndLogTheTick() throws Exception {
        String purpose = newPurpose();
        RecordingSink logs = new RecordingSink();
        WarZonePublishRole role = new WarZonePublishRole(dataSource, config(purpose, 0), rules(), directory(),
                logs);

        assertEquals("grpcPort=0 表示不对外提供服务", -1, role.start());
        WarZoneSnapshot published = awaitPublished(role, purpose);

        assertTrue("读回的快照必须自洽（摘要与内容一致）", published.digestMatches());
        assertEquals("规则给的是 1|2 与 3|4 两组，读回必须是同一批成员",
                List.of(1, 2, 3, 4), WarZoneQueryClient.members(published));
        awaitEvent(logs, LogSinkTickSink.EVENT_TICK);
        assertTrue("启动要有日志，实际：" + logs.events(), logs.events().contains("warzone.role.started"));

        // 重复 tick 必须幂等：同一期只能有一条发布记录（否则每次心跳都会把版本号推高）
        Thread.sleep(TICK_INTERVAL_MS * 8);
        assertEquals("同一期被写了多次（重复 tick 没有走幂等分支）：" + periodCounts(purpose),
                1L, maxPublicationsPerPeriod(purpose));
        assertEquals("不该有失败的轮次（异常会被驱动吞掉并计数）", 0L, role.failedTickCount());

        role.close();
        long afterClose = role.tickCount();
        Thread.sleep(TICK_INTERVAL_MS * 5);
        assertEquals("close 之后不能再有新的 tick", afterClose, role.tickCount());
        assertTrue("关闭要有日志", logs.events().contains("warzone.role.stopped"));
    }

    @Test
    public void shouldServeQueriesWhenGrpcEnabled() throws Exception {
        String purpose = newPurpose();
        int port = freePort();
        WarZonePublishRole role = new WarZonePublishRole(dataSource, config(purpose, port), rules(), directory(),
                new RecordingSink());
        try {
            assertEquals("start 必须返回实际监听端口", port, role.start());
            awaitPublished(role, purpose);

            try (WarZoneQueryClient client = WarZoneQueryClient.connect("127.0.0.1", port, 5_000L)) {
                WarZoneQueryClient.SnapshotReply latest = client.latest(purpose);
                assertTrue("对外必须能查到刚发布的版本，实际：" + latest.status() + " / " + latest.message(),
                        latest.ok());
                assertNotNull("status=OK 时必须带快照", latest.snapshot());
                assertEquals(List.of(1, 2, 3, 4), WarZoneQueryClient.members(latest.snapshot()));
                assertTrue("跨进程传输后摘要必须还能对上", latest.snapshot().digestMatches());
            }
        } finally {
            role.close();
        }
    }

    // ------------------------------------------------------------------ 测试样例

    private WarZonePublishRole.Config config(String purpose, int grpcPort) {
        return new WarZonePublishRole.Config(purpose, ZoneOffset.UTC, 1, 3 * DAY, DAY, TICK_INTERVAL_MS, grpcPort);
    }

    /** 规则覆盖目录里的全部 OPEN 服（1..4）：每期都发，内容固定。 */
    private static WarZoneRuleSource rules() {
        return (purpose, periodKey) -> RuleLookup.found(new WarZoneRule.ExplicitList(purpose, periodKey, 1L,
                List.of(List.of(1, 2), List.of(3, 4))));
    }

    private static Supplier<ZoneDirectorySnapshot> directory() {
        return WarZoneFixtures::directory;
    }

    private WarZoneSnapshot awaitPublished(WarZonePublishRole role, String purpose) throws InterruptedException {
        long deadline = System.currentTimeMillis() + PUBLISH_TIMEOUT_MS;
        while (System.currentTimeMillis() < deadline) {
            var latest = role.store().latest(purpose);
            if (latest.isPresent()) {
                return latest.get();
            }
            Thread.sleep(20L);
        }
        throw new AssertionError("等不到发布结果（" + PUBLISH_TIMEOUT_MS + "ms）：tickCount=" + role.tickCount()
                + "，failedTickCount=" + role.failedTickCount());
    }

    private String newPurpose() {
        String purpose = "r" + System.nanoTime() % 100_000_000L;
        createdPurposes.add(purpose);
        return purpose;
    }

    /**
     * 等某类事件真的被打出来。
     *
     * <p>为什么不能「发布完就直接读 events」：发布写入在 tick 内、日志在 tick <b>末尾</b>才打，
     * 而 {@code latest} 在写入那一刻就可见了 —— 直接读会稳定地读到「还没有 tick 日志」，
     * 于是用例失败在日志上，看起来像「日志没打」，实际只是抢跑。
     */
    private static void awaitEvent(RecordingSink logs, String event) throws InterruptedException {
        long deadline = System.currentTimeMillis() + PUBLISH_TIMEOUT_MS;
        while (System.currentTimeMillis() < deadline) {
            if (logs.events().contains(event)) {
                return;
            }
            Thread.sleep(10L);
        }
        throw new AssertionError("等不到事件 " + event + "，实际只有：" + logs.events());
    }

    /** 同一期被写了几次（按周期键分组）。 */
    private Map<String, Long> periodCounts(String purpose) throws SQLException {
        Map<String, Long> counts = new java.util.TreeMap<>();
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT PeriodKey, COUNT(*) FROM warzone_publication WHERE Purpose = ? GROUP BY PeriodKey")) {
            statement.setString(1, purpose);
            try (var rows = statement.executeQuery()) {
                while (rows.next()) {
                    counts.put(rows.getString(1), rows.getLong(2));
                }
            }
        }
        return counts;
    }

    /** 单个周期被重复写的最大次数；没有记录时为 0。 */
    private long maxPublicationsPerPeriod(String purpose) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT COALESCE(MAX(c), 0) FROM (SELECT COUNT(*) c FROM warzone_publication "
                             + "WHERE Purpose = ? GROUP BY PeriodKey) t")) {
            statement.setString(1, purpose);
            try (var rows = statement.executeQuery()) {
                return rows.next() ? rows.getLong(1) : 0L;
            }
        }
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    /** 记录事件名（断言「有没有打」）；字段形状由 LogSinkTickSinkTest 钉住。 */
    private static final class RecordingSink implements LogSink {

        private final List<String> events = Collections.synchronizedList(new ArrayList<>());

        @Override
        public void log(LogLevel level, String event, Map<String, Object> fields) {
            events.add(event);
        }

        private List<String> events() {
            return List.copyOf(events);
        }
    }

    private static final class DriverManagerDataSource implements DataSource {

        private final Properties properties;

        private DriverManagerDataSource(Properties properties) {
            this.properties = properties;
        }

        @Override
        public Connection getConnection() throws SQLException {
            return DriverManager.getConnection(properties.getProperty("url"),
                    properties.getProperty("user"), properties.getProperty("password"));
        }

        @Override
        public Connection getConnection(String username, String password) throws SQLException {
            return DriverManager.getConnection(properties.getProperty("url"), username, password);
        }

        @Override
        public java.io.PrintWriter getLogWriter() {
            return null;
        }

        @Override
        public void setLogWriter(java.io.PrintWriter out) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void setLoginTimeout(int seconds) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int getLoginTimeout() {
            return 0;
        }

        @Override
        public java.util.logging.Logger getParentLogger() {
            return java.util.logging.Logger.getGlobal();
        }

        @Override
        public <T> T unwrap(Class<T> iface) throws SQLException {
            throw new SQLException("不是包装类");
        }

        @Override
        public boolean isWrapperFor(Class<?> iface) {
            return false;
        }
    }
}
