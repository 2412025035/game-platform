package com.zyd.game.rpc.warzone.store;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import javax.sql.DataSource;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

import com.zyd.game.jdbc.Jdbc;
import com.zyd.game.misc.warzone.PartitionPlan;
import com.zyd.game.misc.warzone.WarZoneNotPublishedException;
import com.zyd.game.misc.warzone.WarZonePartitionCalculator;
import com.zyd.game.misc.warzone.WarZoneRule;
import com.zyd.game.misc.warzone.WarZoneSnapshot;
import com.zyd.game.misc.warzone.publish.PublishMode;
import com.zyd.game.misc.warzone.publish.PublishResult;
import com.zyd.game.misc.zone.ZoneDefinition;
import com.zyd.game.misc.zone.ZoneDirectorySnapshot;
import com.zyd.game.misc.zone.ZoneResourceDefinition;
import com.zyd.game.misc.zone.ZoneStatus;

/**
 * <b>真实数据库上的存储契约用例</b>（MySQL 5.7.44 实测通过）。
 *
 * <p><b>为什么不是「跑一遍 mvn test 就必然执行」</b>：本模块的 pom 里没有 JDBC 驱动
 * （MySQL Connector/J 是 GPL-2.0，与本工程许可不兼容），驱动由部署方提供。所以这组用例
 * 用 {@code -Dplatform.db.properties=<仓库外的 properties>} 显式开启，缺省<b>跳过</b>而不是失败 ——
 * 否则任何没装库的机器上 `mvn -o install` 都会红，而那不是代码问题。
 *
 * <p><b>它钉住的不是 SQL 语法，而是三条契约</b>：
 * 版本号由存储分配（并发不重复）、先判幂等再判乐观锁（重试不产生第二个版本）、
 * 上一版本的开放区间在新版本写入时落成具体终点。
 *
 * <p><b>用例之间互不影响</b>：每个用例用独立 {@code purpose}，结束时按 purpose 删掉四张表的行。
 */
public class JdbcWarZoneStoreTest {

    private static final long DAY = 86_400_000L;
    private static final long T0 = 1_000L * DAY;
    private static final long BASIS = T0 + 10 * DAY;

    private static Properties properties;
    private static DataSource dataSource;

    private JdbcWarZoneStore store;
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
            Assume.assumeNoException("JDBC 驱动不在 classpath（本模块不声明驱动依赖）", e);
        }
        dataSource = new DriverManagerDataSource(properties);
    }

    @Before
    public void createStore() {
        store = new JdbcWarZoneStore(dataSource, () -> 1_700_000_000_000L);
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
    public void publishedVersionShouldBeReadableAsLatestByVersionAndByTime() {
        String purpose = newPurpose();
        PartitionPlan plan = plan(purpose, "2026-11-03", List.of(List.of(1, 2), List.of(3, 4)), BASIS);

        PublishResult published = append(purpose, plan, BASIS, -1L, 0L);
        assertTrue("发布必须成功，实际：" + published.reason(), published.published());
        assertEquals(1L, published.snapshotVersion());

        WarZoneSnapshot latest = store.latest(purpose).orElseThrow();
        assertEquals("摘要必须原样读回，不重算", plan.digest(), latest.digest());
        assertTrue("读回的快照必须自洽（digestMatches）", latest.digestMatches());
        assertEquals(List.of(1, 2, 3, 4), zoneIds(latest));

        assertEquals(1L, store.snapshot(purpose, 1L).orElseThrow().snapshotVersion());
        assertEquals(1L, store.snapshotFor(purpose, BASIS + DAY).snapshotVersion());
        assertEquals(1, store.history(purpose, BASIS, BASIS + DAY).size());
        assertEquals(1L, store.currentRevision(purpose));
    }

    @Test
    public void retryWithSameContentShouldBeIdempotentAndNotCreateSecondVersion() {
        String purpose = newPurpose();
        PartitionPlan plan = plan(purpose, "2026-11-03", List.of(List.of(1, 2), List.of(3, 4)), BASIS);
        append(purpose, plan, BASIS, -1L, 0L);

        // 响应丢失后的重试：内容相同，但手里还是旧修订号 0
        PublishResult retry = append(purpose, plan, BASIS, -1L, 0L);

        assertFalse("幂等命中不写，也不报冲突", retry.published());
        assertEquals("必须拿回第一次分配的版本号", 1L, retry.snapshotVersion());
        assertEquals(1L, retry.revision());
        assertEquals("不能产生第二个版本", 1L, store.latest(purpose).orElseThrow().snapshotVersion());
        assertEquals(1L, store.currentRevision(purpose));
    }

    @Test
    public void staleRevisionWithDifferentContentShouldConflictAndNotWrite() {
        String purpose = newPurpose();
        append(purpose, plan(purpose, "2026-11-03", List.of(List.of(1, 2), List.of(3, 4)), BASIS),
                BASIS, -1L, 0L);

        PartitionPlan other = plan(purpose, "2026-11-04", List.of(List.of(1), List.of(2, 3, 4)), BASIS + DAY);
        PublishResult conflict = append(purpose, other, BASIS + DAY, -1L, 0L);

        assertFalse(conflict.published());
        assertEquals("冲突要带回当前修订号，避免调用方再查一次", 1L, conflict.revision());
        assertTrue("原因要人可读，实际：" + conflict.reason(), conflict.reason().contains("修订号已变化"));
        assertEquals("冲突后存储不能被改动", 1L, store.latest(purpose).orElseThrow().snapshotVersion());
    }

    @Test
    public void newVersionShouldCloseTheOpenEndOfThePreviousOne() {
        String purpose = newPurpose();
        append(purpose, plan(purpose, "2026-11-03", List.of(List.of(1, 2), List.of(3, 4)), BASIS),
                BASIS, -1L, 0L);
        long startV2 = BASIS + 2 * DAY;
        append(purpose, plan(purpose, "2026-11-05", List.of(List.of(1), List.of(2, 3, 4)), startV2),
                startV2, -1L, 1L);

        assertEquals("上一版本的开放区间必须落成新版本起点", startV2,
                store.snapshot(purpose, 1L).orElseThrow().effectiveToMs());
        assertEquals("切换前用 v1", 1L, store.snapshotFor(purpose, BASIS + DAY).snapshotVersion());
        assertEquals("切换后用 v2", 2L, store.snapshotFor(purpose, startV2).snapshotVersion());
    }

    @Test
    public void backdatedPublishShouldBeRejectedAndLeaveNoTrace() {
        String purpose = newPurpose();
        append(purpose, plan(purpose, "2026-11-03", List.of(List.of(1, 2), List.of(3, 4)), BASIS),
                BASIS, -1L, 0L);

        PartitionPlan backdated = plan(purpose, "2026-11-04", List.of(List.of(1), List.of(2, 3, 4)), BASIS);
        try {
            append(purpose, backdated, BASIS - DAY, -1L, 1L);
            fail("倒填历史必须被拒绝（EffectiveWindows 的规则）");
        } catch (IllegalArgumentException expected) {
            assertTrue("原因要带两个时间点，实际：" + expected.getMessage(),
                    expected.getMessage().contains("新版本生效起点必须晚于上一版本"));
        }
        assertEquals("被拒的发布不能留下任何痕迹", 1L, store.currentRevision(purpose));
        assertEquals(1L, store.latest(purpose).orElseThrow().snapshotVersion());
    }

    @Test
    public void snapshotForShouldFailWhenNothingIsEffective() {
        String purpose = newPurpose();
        try {
            store.snapshotFor(purpose, BASIS);
            fail("没有任何版本时必须抛 WarZoneNotPublishedException，而不是返回空");
        } catch (WarZoneNotPublishedException expected) {
            assertTrue(expected.getMessage().contains(purpose));
        }
        assertEquals(0L, store.currentRevision(purpose));
        assertEquals(Optional.empty(), store.latest(purpose));
    }

    @Test
    public void excludedZoneShouldReturnNullInsteadOfThrowing() {
        String purpose = newPurpose();
        // zone 4 在目录里是 CLOSED —— 这才是「被排除」的合法来源
        append(purpose, plan(purpose, "2026-11-03", List.of(List.of(1, 2), List.of(3)),
                directoryWithClosedZone(4), BASIS), BASIS, -1L, 0L);

        assertNull("被排除是合法结果，不是异常", store.warZoneOf(purpose, BASIS, 4));
        assertEquals("其余服照常路由", 0, store.warZoneOf(purpose, BASIS, 1).groupIndex());
    }

    /**
     * <b>并发发布绝不能分配同一个版本号</b>。
     *
     * <p>三种结果都是合法的（2026-11-23 修：原先只认前两种，第三种被当成失败 → 全量构建偶发红）：
     * <ol>
     *   <li><b>发布成功</b>：版本号由存储分配，互不重复；</li>
     *   <li><b>修订号冲突</b>：调用方带来的 {@code expectedRevision} 已经过期（返回值里 {@code published=false}）；</li>
     *   <li><b>{@code from} 单调性拒绝</b>（{@code IllegalArgumentException}）：另一个线程先用<b>更晚的</b>
     *       {@code from} 发布成功，本线程的 {@code from} 就变成「不晚于上一版本」了。这是存储的硬规则
     *       （同一时刻或更早会让 {@code snapshotFor} 在该时刻有两个答案），<b>不是缺陷</b>；
     *       4 个线程的 {@code from} 各不相同，谁先落地由调度决定，所以这条必然偶发。</li>
     * </ol>
     * 判据因此是：**除第 3 种以外的异常一律算失败**；且至少要有一条成功（否则这条用例什么都没验证）。
     */
    @Test
    public void concurrentPublishesShouldNeverAllocateTheSameVersion() throws Exception {
        String purpose = newPurpose();
        int threads = 4;
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        AtomicInteger published = new AtomicInteger();
        AtomicInteger rejectedByFromOrdering = new AtomicInteger();
        List<Long> versions = Collections.synchronizedList(new ArrayList<>());
        List<Throwable> failures = Collections.synchronizedList(new ArrayList<>());

        for (int i = 0; i < threads; i++) {
            int index = i;
            Thread worker = new Thread(() -> {
                try {
                    start.await();
                    // 每个线程内容不同；expectedRevision 取「发起时看到的当前值」，冲突是预期结果之一
                    long revision = store.currentRevision(purpose);
                    PartitionPlan plan = plan(purpose, "2026-11-0" + (3 + index),
                            List.of(List.of(1), List.of(2, 3, 4)), BASIS + index * DAY);
                    PublishResult result = append(purpose, plan, BASIS + index * DAY, -1L, revision);
                    if (result.published()) {
                        published.incrementAndGet();
                        versions.add(result.snapshotVersion());
                    }
                } catch (IllegalArgumentException e) {
                    // 也是预期结果：另一个线程先用**更晚的** from 发布成功，本线程的 from 就变成
                    // 「不晚于上一版本」了 —— 存储的单调性规则（同一时刻/更早会让 snapshotFor
                    // 在该时刻有两个答案）。只在**消息不是这条规则**时才记为失败。
                    if (String.valueOf(e.getMessage()).contains("新版本生效起点必须晚于上一版本")) {
                        rejectedByFromOrdering.incrementAndGet();
                    } else {
                        failures.add(e);
                    }
                } catch (Throwable e) {
                    failures.add(e);
                } finally {
                    done.countDown();
                }
            }, "publish-" + i);
            worker.start();
        }
        start.countDown();
        assertTrue("并发发布必须在 30s 内结束", done.await(30, java.util.concurrent.TimeUnit.SECONDS));
        assertTrue("并发发布不应抛异常（from 单调性拒绝除外），实际：" + failures, failures.isEmpty());
        assertTrue("至少要有一次发布成功，否则这条用例什么都没验证（from 单调性拒绝 "
                        + rejectedByFromOrdering.get() + " 次）",
                published.get() >= 1);

        assertEquals("成功的版本号不能重复（版本号由存储分配）", published.get(),
                (int) versions.stream().distinct().count());
        assertEquals("修订号必须等于成功次数", published.get(), store.currentRevision(purpose));
        assertEquals("最新版本号必须等于成功次数", published.get(),
                store.latest(purpose).orElseThrow().snapshotVersion());
    }

    /**
     * <b>生效起点必须晚于上一版本</b>（确定性用例，2026-11-23 加）。
     *
     * <p>为什么单独一条：并发用例里这条规则只在「后发起的线程 {@code from} 更早、且它读到的
     * revision 恰好已经是最新」时才触发 —— 是竞态，不能指望它稳定覆盖（实测 5 次单跑全绿，
     * 全量构建里偶发一次）。这里按顺序构造：先发 {@code BASIS+3d}，再用**正确的** revision
     * 发 {@code BASIS+1d}。
     *
     * <p>规则本身是硬要求：同一时刻或更早会让 {@code snapshotFor} 在该时刻有两个答案
     * （旧版本还在生效，新版本也声称已生效）。
     */
    @Test
    public void publishingAnEarlierEffectiveTimeIsRejected() {
        String purpose = newPurpose();
        PublishResult first = append(purpose, plan(purpose, "2026-11-06",
                List.of(List.of(1), List.of(2, 3, 4)), BASIS + 3 * DAY), BASIS + 3 * DAY, -1L, 0L);
        assertTrue("第一条发布必须成功：" + first.reason(), first.published());

        try {
            append(purpose, plan(purpose, "2026-11-04",
                    List.of(List.of(1), List.of(2, 3, 4)), BASIS + DAY), BASIS + DAY, -1L,
                    store.currentRevision(purpose));
            fail("生效起点早于上一版本必须被拒绝（否则 snapshotFor 在该时刻有两个答案）");
        } catch (IllegalArgumentException expected) {
            assertTrue("拒绝原因要能定位到规则本身，实际：" + expected.getMessage(),
                    String.valueOf(expected.getMessage()).contains("新版本生效起点必须晚于上一版本"));
        }
        assertEquals("被拒绝的发布不能留下任何痕迹", 1L, store.currentRevision(purpose));
        assertEquals(1L, store.latest(purpose).orElseThrow().snapshotVersion());
    }

    @Test
    public void operatorAndDiffShouldBeRecorded() {
        String purpose = newPurpose();
        store.append(purpose, plan(purpose, "2026-11-03", List.of(List.of(1, 2), List.of(3, 4)), BASIS),
                BASIS, -1L, 0L, "gm#1", PublishMode.NORMAL);
        long startV2 = BASIS + 2 * DAY;
        store.append(purpose, plan(purpose, "2026-11-05", List.of(List.of(1), List.of(2, 3, 4)), startV2),
                startV2, -1L, 1L, "gm#2", PublishMode.NORMAL);

        Jdbc jdbc = new Jdbc(dataSource);
        assertEquals("操作来源必须原样存下（发布记录要能回答「是谁改的」）", "gm#2",
                jdbc.queryString("SELECT Operator FROM warzone_publication WHERE Purpose = ? AND SnapshotVersion = ?",
                        purpose, 2L).orElse(""));
        String diff = jdbc.queryString(
                "SELECT DiffSummary FROM warzone_publication WHERE Purpose = ? AND SnapshotVersion = ?",
                purpose, 2L).orElse("");
        assertTrue("差异摘要必须由存储实现算出来（调用方不传），实际：" + diff, !diff.isBlank());
        assertEquals("第一个版本没有上一版，差异应为空", null,
                jdbc.queryString("SELECT DiffSummary FROM warzone_publication WHERE Purpose = ? AND SnapshotVersion = ?",
                        purpose, 1L).orElse(null));
    }

    @Test
    public void samePeriodRepublishShouldRequireForce() {
        String purpose = newPurpose();
        store.append(purpose, plan(purpose, "2026-11-03", List.of(List.of(1, 2), List.of(3, 4)), BASIS),
                BASIS, -1L, 0L, "gm#1", PublishMode.NORMAL);

        // 同一期再来一版：会把这一期切成两段，NORMAL 必须拒绝
        try {
            store.append(purpose, plan(purpose, "2026-11-03", List.of(List.of(1), List.of(2, 3, 4)), BASIS + DAY),
                    BASIS + DAY, -1L, 1L, "gm#2", PublishMode.NORMAL);
            fail("同期重发必须要求显式 FORCE");
        } catch (IllegalArgumentException expected) {
            assertTrue("消息要说明需要 FORCE，实际：" + expected.getMessage(),
                    expected.getMessage().contains("FORCE"));
        }
        assertEquals("被拒的强改不能留下痕迹", 1L, store.currentRevision(purpose));

        // 显式 FORCE 才放行，并留痕
        PublishResult forced = store.append(purpose,
                plan(purpose, "2026-11-03", List.of(List.of(1), List.of(2, 3, 4)), BASIS + DAY),
                BASIS + DAY, -1L, 1L, "gm#2", PublishMode.FORCE);
        assertTrue("FORCE 必须放行，实际：" + forced.reason(), forced.published());

        Jdbc jdbc = new Jdbc(dataSource);
        assertEquals("强改必须在记录里留痕", 1L,
                jdbc.queryLong("SELECT Forced FROM warzone_publication WHERE Purpose = ? AND SnapshotVersion = ?",
                        purpose, 2L).orElse(-1));
        assertEquals("普通换期不能留强改痕迹", 0L,
                jdbc.queryLong("SELECT Forced FROM warzone_publication WHERE Purpose = ? AND SnapshotVersion = ?",
                        purpose, 1L).orElse(-1));
    }

    // ------------------------------------------------------------------ 便利方法
    /** 用例统一以 {@code gm#test} 发布；真实来源的校验在专门的用例里。 */
    private PublishResult append(String purpose, PartitionPlan plan, long effectiveFromMs, long effectiveToMs,
                                 long expectedRevision) {
        return store.append(purpose, plan, effectiveFromMs, effectiveToMs, expectedRevision, "gm#test",
                PublishMode.NORMAL);
    }
    // ------------------------------------------------------------------ 测试样例

    private String newPurpose() {
        String purpose = "t" + System.nanoTime() % 100_000_000L;
        createdPurposes.add(purpose);
        return purpose;
    }

    private static PartitionPlan plan(String purpose, String periodKey, List<List<Integer>> groups, long basisMs) {
        return plan(purpose, periodKey, groups, directoryWithClosedZone(0), basisMs);
    }

    private static PartitionPlan plan(String purpose, String periodKey, List<List<Integer>> groups,
                                      ZoneDirectorySnapshot directory, long basisMs) {
        return WarZonePartitionCalculator.plan(
                new WarZoneRule.ExplicitList(purpose, periodKey, 1L, groups), directory, basisMs);
    }

    private static ZoneDirectorySnapshot directoryWithClosedZone(int closedZoneId) {
        List<ZoneDefinition> zones = new ArrayList<>();
        List<ZoneResourceDefinition> resources = new ArrayList<>();
        for (int zoneId = 1; zoneId <= 4; zoneId++) {
            ZoneStatus status = zoneId == closedZoneId ? ZoneStatus.CLOSED : ZoneStatus.OPEN;
            zones.add(new ZoneDefinition(zoneId, "zone-" + zoneId, T0 + (zoneId - 1) * DAY, status, zoneId, null));
            resources.add(new ZoneResourceDefinition(zoneId, List.of(zoneId)));
        }
        return new ZoneDirectorySnapshot(1L, T0, zones, resources);
    }

    private static List<Integer> zoneIds(WarZoneSnapshot snapshot) {
        List<Integer> all = new ArrayList<>();
        snapshot.warZones().forEach(warZone -> all.addAll(warZone.zoneIds()));
        all.sort(Integer::compare);
        return all;
    }

    /** 最简 DataSource：每次 {@code getConnection} 都新建（用例量小，不需要池）。 */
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
