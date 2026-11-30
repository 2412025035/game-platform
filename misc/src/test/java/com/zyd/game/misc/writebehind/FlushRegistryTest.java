package com.zyd.game.misc.writebehind;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.Test;

/**
 * {@link FlushRegistry} 的语义：<b>按间隔刷 / 失败计数与恢复 / 积压告警 / 关服带重试排空 / 注册校验</b>。
 *
 * <h2>为什么每条都要有用例</h2>
 * 这些都是「不报错但让人误判」的形状：刷早了浪费往返、刷晚了丢数据、
 * 失败不计数则 {@code print_info} 一片绿、关服只试一次则一次瞬时故障丢一批资产。
 */
public class FlushRegistryTest {

    /** 可注入成功/失败与待落库条数的目标。 */
    private static class FakeTarget implements FlushTarget {

        private final String name;

        private int pending;

        private int flushAttempts;

        private RuntimeException failure;

        private FakeTarget(String name, int pending) {
            this.name = name;
            this.pending = pending;
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public long defaultIntervalMs() {
            return 1_000L;
        }

        @Override
        public long minIntervalMs() {
            return 200L;
        }

        @Override
        public long maxIntervalMs() {
            return 10_000L;
        }

        @Override
        public int pendingCount() {
            return pending;
        }

        @Override
        public FlushOutcome flush() {
            flushAttempts++;
            if (failure != null) {
                throw failure;
            }
            int written = pending;
            pending = 0;
            return new FlushOutcome(written, "written=" + written);
        }

        @Override
        public List<Map<String, Object>> snapshotPending() {
            List<Map<String, Object>> entries = new ArrayList<>();
            for (int i = 0; i < pending; i++) {
                entries.add(Map.of("kind", "probe", "n", i));
            }
            return entries;
        }

        @Override
        public int restorePending(List<Map<String, Object>> entries) {
            pending += entries.size();
            return entries.size();
        }
    }

    private final Map<String, String> params = new HashMap<>();

    private final AtomicLong now = new AtomicLong(1_795_766_400_000L);

    private FlushRegistry registry() {
        return new FlushRegistry((table, key) -> Optional.ofNullable(params.get(table + "." + key)),
                now::get);
    }

    private static boolean mentions(List<FlushNotice> notices, String fragment) {
        for (FlushNotice notice : notices) {
            if (notice.message().contains(fragment)) {
                return true;
            }
        }
        return false;
    }

    @Test
    public void flushHappensOnlyWhenTheIntervalElapsed() {
        FakeTarget target = new FakeTarget("item", 3);
        FlushRegistry registry = registry().register(target);

        registry.tick();
        assertEquals("刚注册时不该立刻刷", 0, target.flushAttempts);

        now.addAndGet(1_000L);
        registry.tick();
        assertEquals(1, target.flushAttempts);
        assertEquals(0, target.pendingCount());
    }

    @Test
    public void paramIntervalIsHonoured() {
        params.put("item.flushIntervalMs", "5000");
        FakeTarget target = new FakeTarget("item", 1);
        FlushRegistry registry = registry().register(target);

        now.addAndGet(4_999L);
        registry.tick();
        assertEquals(0, target.flushAttempts);

        now.addAndGet(1L);
        registry.tick();
        assertEquals(1, target.flushAttempts);
    }

    @Test
    public void eachModuleKeepsItsOwnInterval() {
        // 「按各小模块的频度自由调」是这套抽象的核心诉求：两个模块同时在册，
        // 一个 500ms、一个 2000ms —— 谁到点谁刷，互不牵连。
        params.put("item.flushIntervalMs", "500");
        params.put("mail.flushIntervalMs", "2000");
        FakeTarget item = new FakeTarget("item", 1);
        FakeTarget mail = new FakeTarget("mail", 1);
        FlushRegistry registry = registry().register(item).register(mail);

        now.addAndGet(500L);
        registry.tick();
        assertEquals("item 到点，刷一次", 1, item.flushAttempts);
        assertEquals("mail 未到点，不刷", 0, mail.flushAttempts);

        item.pending = 1;
        now.addAndGet(1_500L);   // 距上次 tick 2000ms：mail 到点，item 也到点
        registry.tick();
        assertEquals("item 再次到点", 2, item.flushAttempts);
        assertEquals("mail 到点，刷一次", 1, mail.flushAttempts);
    }

    @Test
    public void failureIsCountedAndDoesNotStopOtherModules() {
        FakeTarget bad = new FakeTarget("item", 2);
        bad.failure = new IllegalStateException("库连不上");
        FakeTarget good = new FakeTarget("mail", 1);
        FlushRegistry registry = registry().register(bad).register(good);

        now.addAndGet(1_000L);
        registry.tick();

        assertEquals("失败不能让异常抛给调度器（抛了这条周期任务会被摘掉）", 1, bad.flushAttempts);
        assertEquals("其它模块照常刷", 1, good.flushAttempts);
        assertTrue(registry.status(), registry.status().contains("failures=1"));
        assertTrue(registry.status(), registry.status().contains("consecutiveFailures=1"));
        assertTrue("失败要留下原因：" + registry.status(), registry.status().contains("库连不上"));
        assertTrue(mentions(registry.drainNotices(), "刷库失败"));
    }

    @Test
    public void recoveryIsReportedOnce() {
        FakeTarget target = new FakeTarget("item", 1);
        target.failure = new IllegalStateException("库连不上");
        FlushRegistry registry = registry().register(target);

        now.addAndGet(1_000L);
        registry.tick();
        registry.drainNotices();

        target.failure = null;
        now.addAndGet(1_000L);
        registry.tick();

        assertTrue("恢复必须留一条：否则「失败过一阵」只存在于没人在看的 WARN 里",
                mentions(registry.drainNotices(), "刷库恢复"));
        assertTrue(registry.status(), registry.status().contains("consecutiveFailures=") == false);
    }

    @Test
    public void backlogIsWarnedWhilePending() {
        params.put("item.flushIntervalMs", "10000");
        FakeTarget target = new FakeTarget("item", 5);
        FlushRegistry registry = registry().register(target);

        now.addAndGet(1_000L);
        registry.tick();
        assertFalse("刚积压不该立刻告警", mentions(registry.drainNotices(), "积压"));

        now.addAndGet(FlushRegistry.BACKLOG_WARN_MS);
        registry.tick();
        assertTrue("积压超过阈值要告警：" + registry.status(), mentions(registry.drainNotices(), "积压"));
    }

    @Test
    public void drainRetriesUntilItSucceeds() {
        FakeTarget target = new FakeTarget("item", 4);
        target.failure = new IllegalStateException("瞬时失败");
        FlushRegistry registry = registry().register(target);

        // 第一次尝试失败，之后成功：排空必须重试，而不是「刷一次就放弃」。
        Thread flipper = new Thread(() -> {
            try {
                Thread.sleep(60);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            target.failure = null;
        });
        flipper.start();

        FlushRegistry.DrainResult result = registry.drainOnShutdown(3_000L);

        assertTrue("重试成功时应当 clean，实际：" + result, result.clean());
        assertEquals(0, result.remaining());
        assertTrue("应当尝试了不止一次：" + result, result.attempts() > 1);
        assertEquals(0, target.pendingCount());
    }

    @Test
    public void drainReportsUnflushedContentWhenBudgetRunsOut() {
        FakeTarget target = new FakeTarget("item", 4);
        target.failure = new IllegalStateException("库一直不可用");
        FlushRegistry registry = registry().register(target);

        FlushRegistry.DrainResult result = registry.drainOnShutdown(300L);

        assertFalse("预算用完仍失败必须如实报，调用方据此落盘兜底", result.clean());
        assertEquals(4, result.remaining());
        assertTrue(result.lastError(), result.lastError().contains("库一直不可用"));
    }

    @Test
    public void drainWithZeroBudgetTriesOnce() {
        FakeTarget target = new FakeTarget("item", 1);
        FlushRegistry registry = registry().register(target);

        FlushRegistry.DrainResult result = registry.drainOnShutdown(0L);

        assertTrue(result.clean());
        assertEquals(1, result.attempts());
    }

    @Test
    public void flushNowIsImmediateAndReportsFailure() {
        FakeTarget target = new FakeTarget("item", 2);
        FlushRegistry registry = registry().register(target);

        assertTrue(registry.flushNow("item"));
        assertEquals(0, target.pendingCount());

        target.failure = new IllegalStateException("库连不上");
        target.pending = 1;
        assertFalse("失败要回 false（启动补写据此决定保不保留文件）", registry.flushNow("item"));
    }

    @Test
    public void duplicateOrDottedNamesAreRejected() {
        FlushRegistry registry = registry().register(new FakeTarget("item", 0));

        try {
            registry.register(new FakeTarget("item", 0));
            fail("同名注册两次会变成「刷两遍」或「悄悄顶掉前一个」");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("已经注册"));
        }

        try {
            registry.register(new FakeTarget("a.b", 0));
            fail("模块名带点会让「显示用的 表.键」有歧义");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("不能带点"));
        }
    }

    @Test
    public void minIntervalMustNotBeCoarserThanTheTick() {
        FlushTarget tooFine = new FlushTarget() {
            @Override
            public String name() {
                return "fast";
            }

            @Override
            public long defaultIntervalMs() {
                return 100L;
            }

            @Override
            public long minIntervalMs() {
                return 50L;
            }

            @Override
            public long maxIntervalMs() {
                return 1_000L;
            }

            @Override
            public int pendingCount() {
                return 0;
            }

            @Override
            public FlushOutcome flush() {
                return FlushOutcome.none();
            }

            @Override
            public List<Map<String, Object>> snapshotPending() {
                return List.of();
            }

            @Override
            public int restorePending(List<Map<String, Object>> entries) {
                return 0;
            }
        };

        try {
            registry().register(tooFine);
            fail("最小间隔比节拍还细时，「最小间隔」会被节拍抬上去、变成一句空话");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("调度节拍"));
        }
    }

    @Test
    public void statusIsDisabledWhenNothingRegistered() {
        assertEquals("disabled", registry().status());
        assertEquals(0, registry().pendingCount());
    }

    @Test
    public void duplicateDriversAreDetectedWhenEnabled() throws Exception {
        FakeTarget target = new FakeTarget("item", 0);
        FlushRegistry registry = registry().register(target).enableDuplicateTickDetection();

        // 正常节奏：两次 tick 之间隔一个节拍 —— 不该告警。
        registry.tick();
        Thread.sleep(FlushRegistry.TICK_MS);
        registry.tick();
        assertFalse("单任务不该被误报：" + registry.status(), mentions(registry.drainNotices(), "第二个周期任务"));

        // 第二个驱动者：两条线程各自按节拍的一半调 tick → 观测到的间隔小于节拍/2。
        java.util.concurrent.atomic.AtomicBoolean running = new java.util.concurrent.atomic.AtomicBoolean(true);
        Thread extra = new Thread(() -> {
            while (running.get()) {
                registry.tick();
                try {
                    Thread.sleep(FlushRegistry.DUPLICATE_TICK_GAP_MS / 4);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        });
        extra.start();
        try {
            for (int i = 0; i < 20; i++) {
                registry.tick();
                Thread.sleep(FlushRegistry.DUPLICATE_TICK_GAP_MS / 4);
            }
        } finally {
            running.set(false);
            extra.join();
        }

        assertTrue("间隔明显小于节拍时必须告警（否则「两条任务在刷」只能靠人看监控发现）："
                + registry.status(), mentions(registry.drainNotices(), "第二个周期任务"));
        assertTrue("状态里要能看到 tick 间隔，便于事后判断：" + registry.status(),
                registry.status().contains("tickGapMs="));
    }

    @Test
    public void duplicateDetectionIsOffByDefault() {
        // 用例会高频手动 tick（百万次循环里没有真实间隔），那不是故障 —— 默认关闭，
        // 否则每一条现有用例都会被这条告警污染。
        FlushRegistry registry = registry().register(new FakeTarget("item", 0));
        for (int i = 0; i < 100; i++) {
            registry.tick();
        }
        assertFalse(mentions(registry.drainNotices(), "第二个周期任务"));
        assertTrue(registry.status(), registry.status().contains("ticks=100"));
    }

    @Test
    public void stalledTickIsReported() throws Exception {
        // 一次刷库卡住（例如 JDBC 读到一半网络断了）：调度是 WithFixedDelay，
        // 上一轮不结束就不会有下一轮 —— 积压告警也在那一轮里，所以必须由另一条任务来喊。
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        FakeTarget slow = new FakeTarget("item", 1) {
            @Override
            public FlushOutcome flush() {
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return super.flush();
            }
        };
        FlushRegistry registry = registry().register(slow);
        now.addAndGet(1_000L); // 越过间隔，这一轮才会真的进 flush()

        Thread flusher = new Thread(registry::tick);
        flusher.start();
        try {
            assertTrue("刚开始跑不该报卡住", registry.stalled().isEmpty());

            Thread.sleep(FlushRegistry.STALLED_TICK_MS + 200L);
            String message = registry.stalled().orElse("");
            assertTrue("超过阈值必须报出来（否则刷库停了没人知道）：" + message,
                    message.contains("还没结束"));
            assertTrue(message, message.contains("WithFixedDelay"));
            assertTrue("状态里也要能看到这一轮跑了多久：" + registry.status(),
                    registry.status().contains("tickRunningMs="));
        } finally {
            release.countDown();
            flusher.join();
        }

        assertTrue("跑完之后就不该再报卡住", registry.stalled().isEmpty());
    }
}
