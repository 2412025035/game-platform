package com.zyd.game.rpc.warzone;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.After;
import org.junit.Test;

import com.zyd.game.misc.warzone.PartitionPlan;
import com.zyd.game.misc.warzone.WarZoneRule;
import com.zyd.game.misc.warzone.WarZoneSnapshot;
import com.zyd.game.misc.warzone.publish.PeriodicPublisher;
import com.zyd.game.misc.warzone.publish.PublicationSchedule;
import com.zyd.game.misc.warzone.publish.PublishMode;
import com.zyd.game.misc.warzone.publish.PublishResult;
import com.zyd.game.misc.warzone.publish.RuleLookup;
import com.zyd.game.misc.warzone.publish.TickReport;
import com.zyd.game.misc.warzone.publish.WarZonePublicationService;
import com.zyd.game.misc.warzone.publish.WarZoneRepository;
import com.zyd.game.rpc.warzone.publish.PeriodicPublishDriver;

/**
 * 调度驱动的<b>节拍与失败可见性</b>（真实 {@link ScheduledExecutorService}，不是假定时器）。
 *
 * <p>这里刻意<b>不测业务判定</b>（「该不该发」在 {@code PeriodicPublisherTest} 里用注入的 {@code nowMs} 测）。
 * 本类只钉三件与线程有关、在纯逻辑测试里测不到的事：
 * <ul>
 *   <li>启动即跑一轮，并且会重复；</li>
 *   <li>{@code close()} 之后不再跑；</li>
 *   <li><b>一轮抛异常不会让调度永久停摆</b> —— {@code scheduleWithFixedDelay} 的任务一旦抛异常，
 *       后续执行会被静默取消，这是「发布角色在跑、但再也没发过版本」的典型成因。</li>
 * </ul>
 */
public class PeriodicPublishDriverTest {

    private static final long DAY = WarZoneFixtures.DAY;
    private static final long INTERVAL_MS = 40L;

    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "publish-driver-test");
        thread.setDaemon(true);
        return thread;
    });
    private final List<PeriodicPublishDriver> drivers = new ArrayList<>();

    @After
    public void stopAll() {
        for (PeriodicPublishDriver driver : drivers) {
            driver.close();
        }
        executor.shutdownNow();
    }

    @Test
    public void startShouldTickImmediatelyAndKeepRepeating() throws Exception {
        CountingSink sink = new CountingSink(2);
        PeriodicPublishDriver driver = newDriver(publisher(new TestWarZoneStore()), sink);

        assertTrue("第一次 start 必须真的启动", driver.start());
        assertTrue("首轮是立即执行的，随后按间隔重复（60s 内至少两轮）",
                sink.awaitTicks(60_000L));
        assertTrue(driver.tickCount() >= 2L);
    }

    @Test
    public void closeShouldStopFurtherTicks() throws Exception {
        CountingSink sink = new CountingSink(1);
        PeriodicPublishDriver driver = newDriver(publisher(new TestWarZoneStore()), sink);
        driver.start();
        assertTrue(sink.awaitTicks(60_000L));

        driver.close();
        long afterClose = driver.tickCount();
        Thread.sleep(INTERVAL_MS * 5);
        assertEquals("close 之后不能再有新的一轮", afterClose, driver.tickCount());
    }

    @Test
    public void failureInOneTickShouldNotStopTheSchedule() throws Exception {
        // 等两次失败：第一次只能证明「报出来了」，第二次才证明「调度还在跑」
        CountingSink sink = new CountingSink(2, 2);
        PeriodicPublishDriver driver = newDriver(publisher(new ThrowingRepository()), sink);

        driver.start();

        assertTrue("失败也要被报告出来（onFailure），并且要能等到第二次",
                sink.awaitFailures(60_000L));
        assertTrue("一次失败之后调度必须继续（否则就是永久停摆）", driver.failedTickCount() >= 2L);
        assertEquals("失败不算成功轮次", 0L, driver.tickCount());
        assertEquals("失败原因要带出来，实际：" + sink.failureMessages(),
                true, sink.failureMessages().stream().anyMatch(message -> message.contains("模拟存储不可用")));
    }

    @Test
    public void tickNowShouldShareTheSamePath() {
        CountingSink sink = new CountingSink(1);
        PeriodicPublishDriver driver = newDriver(publisher(new TestWarZoneStore()), sink);

        TickReport report = driver.tickNow();

        assertNotNull("手动触发必须返回报告", report);
        assertEquals(1L, driver.tickCount());
        assertEquals("手动触发也要走 sink（否则告警只在调度路径上生效）", 1, sink.ticks());
    }

    @Test
    public void tickNowFailureShouldBeReportedAndCounted() {
        CountingSink sink = new CountingSink(1);
        PeriodicPublishDriver driver = newDriver(publisher(new ThrowingRepository()), sink);

        assertNull("失败时没有报告", driver.tickNow());
        assertEquals(1L, driver.failedTickCount());
        assertEquals(1, sink.failures());
    }

    @Test
    public void startShouldBeIdempotent() {
        PeriodicPublishDriver driver = newDriver(publisher(new TestWarZoneStore()), new CountingSink(1));

        assertTrue(driver.start());
        assertFalse("重复 start 不能排第二次调度（否则每轮会跑两遍）", driver.start());
        assertEquals(INTERVAL_MS, driver.intervalMs());
    }

    // ------------------------------------------------------------------ 测试样例

    private PeriodicPublishDriver newDriver(PeriodicPublisher publisher, CountingSink sink) {
        PeriodicPublishDriver driver = new PeriodicPublishDriver(executor, publisher, INTERVAL_MS,
                () -> WarZoneFixtures.BASIS + DAY, sink);
        drivers.add(driver);
        return driver;
    }

    /** 用真实的 {@link PeriodicPublisher}：规则覆盖目录里的全部 OPEN 服，发布走给定的仓储。 */
    private static PeriodicPublisher publisher(WarZoneRepository repository) {
        PublicationSchedule schedule = new PublicationSchedule(WarZoneFixtures.PURPOSE, ZoneOffset.UTC, 1, 3 * DAY,
                DAY);
        RuleLookup rule = RuleLookup.found(new WarZoneRule.ExplicitList(WarZoneFixtures.PURPOSE, "any-period", 1L,
                List.of(List.of(1, 2), List.of(3, 4))));
        // 周期键由 schedule 算出来，规则按「请求的周期键」返回（与真实规则源一致）
        com.zyd.game.misc.warzone.publish.WarZoneRuleSource rules = (purpose, periodKey) ->
                RuleLookup.found(new WarZoneRule.ExplicitList(purpose, periodKey, 1L,
                        List.of(List.of(1, 2), List.of(3, 4))));
        WarZonePublicationService service = new WarZonePublicationService() {
            @Override
            public PartitionPlan preview(WarZoneRule ignored, com.zyd.game.misc.zone.ZoneDirectorySnapshot directory,
                                         long basisMs) {
                return com.zyd.game.misc.warzone.WarZonePartitionCalculator.plan(ignored, directory, basisMs);
            }

            @Override
            public PublishResult publish(String purpose, PartitionPlan plan, long effectiveFromMs,
                                         long effectiveToMs, long expectedRevision, String operator,
                                         PublishMode mode) {
                return repository.append(purpose, plan, effectiveFromMs, effectiveToMs, expectedRevision,
                        operator, mode);
            }
        };
        return new PeriodicPublisher(schedule, rules, WarZoneFixtures::directory, service, repository);
    }

    /** 仓储里读历史就炸：模拟「存储不可用」，用来验证驱动不会因此停摆。 */
    private static final class ThrowingRepository implements WarZoneRepository {

        @Override
        public java.util.Optional<WarZoneSnapshot> latest(String purpose) {
            throw new IllegalStateException("模拟存储不可用");
        }

        @Override
        public java.util.Optional<WarZoneSnapshot> snapshot(String purpose, long snapshotVersion) {
            throw new IllegalStateException("模拟存储不可用");
        }

        @Override
        public List<WarZoneSnapshot> history(String purpose, long fromMs, long toMs) {
            throw new IllegalStateException("模拟存储不可用");
        }

        @Override
        public long currentRevision(String purpose) {
            throw new IllegalStateException("模拟存储不可用");
        }

        @Override
        public PublishResult append(String purpose, PartitionPlan plan, long effectiveFromMs, long effectiveToMs,
                                    long expectedRevision, String operator, PublishMode mode) {
            throw new IllegalStateException("模拟存储不可用");
        }
    }

    /** 记录 tick 次数与失败原因；用 latch 让用例不靠 sleep 对齐。 */
    private static final class CountingSink implements PeriodicPublishDriver.TickSink {

        private final AtomicInteger ticks = new AtomicInteger();
        private final AtomicInteger failures = new AtomicInteger();
        private final List<String> failureMessages = Collections.synchronizedList(new ArrayList<>());
        private final CountDownLatch tickLatch;
        private final CountDownLatch failureLatch;

        private CountingSink(int expectedTicks) {
            this(expectedTicks, 1);
        }

        private CountingSink(int expectedTicks, int expectedFailures) {
            this.tickLatch = new CountDownLatch(expectedTicks);
            this.failureLatch = new CountDownLatch(expectedFailures);
        }

        @Override
        public void onTick(TickReport report) {
            ticks.incrementAndGet();
            tickLatch.countDown();
        }

        @Override
        public void onFailure(long nowMs, RuntimeException error) {
            failures.incrementAndGet();
            failureMessages.add(error.getMessage() == null ? error.toString() : error.getMessage());
            failureLatch.countDown();
        }

        private boolean awaitTicks(long timeoutMs) throws InterruptedException {
            return tickLatch.await(timeoutMs, TimeUnit.MILLISECONDS);
        }

        private boolean awaitFailures(long timeoutMs) throws InterruptedException {
            return failureLatch.await(timeoutMs, TimeUnit.MILLISECONDS);
        }

        private int ticks() {
            return ticks.get();
        }

        private int failures() {
            return failures.get();
        }

        private List<String> failureMessages() {
            return List.copyOf(failureMessages);
        }
    }
}
