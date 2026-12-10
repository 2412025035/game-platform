package com.zyd.game.actor.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

/**
 * <b>邮箱满时的有界重试：值语义 + 端到端接线</b>。
 *
 * <h2>为什么要有这条用例</h2>
 * 重试是"可选但默认关闭"的能力，它有两个容易写错的地方，而且都不会被别的用例碰到：
 * <ul>
 *   <li><b>退避表算错</b>：写成本次等于上次、或漏掉封顶，表现为"重试几乎不等待"或"等成了几秒"。
 *       这里直接把 1/2/4/8/8 这五个数钉住；</li>
 *   <li><b>根本没接线</b>：{@code ActorManager} 里加了重试，入口模板却没传下去（或反过来），
 *       表现是"配了重试但一点也不生效"，而编译、其余用例全绿。所以下面两条端到端用例
 *       走的是 {@code ActorTypeEntry#submit(ActorKey, Runnable, ActorSubmitRetry)}，
 *       而不是直接调内部循环。</li>
 * </ul>
 *
 * <h2>怎么做到确定性</h2>
 * 端到端两条都不猜"邮箱容量是多少"：先用一个闩把执行位占住，然后一直提交到被拒为止
 * （"满"是观测出来的，不是假设出来的）。重试成功那条用一个独立线程延迟放行，
 * 于是"在重试窗口内腾出空位"是确定的，不依赖调度时序。
 */
public class ActorSubmitRetryTest {

    private static final String MODULE = "actor_submit_retry_test";
    private static final long WAIT_SECONDS = 20L;

    /** 用例专用入口。额度给 8（够用即可），容量走档位默认值 —— 本用例不假设具体数字。 */
    private static final class RetryLane extends ActorTypeEntry {

        private static final RetryLane INSTANCE = new RetryLane();

        private RetryLane() {
            super(MODULE, ActorLane.NORMAL, 8);
        }

        static void submit(long subjectId, Runnable action) {
            INSTANCE.submit(ActorKey.of(MODULE, "subject", subjectId), action);
        }

        static void submit(long subjectId, Runnable action, ActorSubmitRetry retry) {
            INSTANCE.submit(ActorKey.of(MODULE, "subject", subjectId), action, retry);
        }
    }

    @Test
    public void backoffScheduleDoublesUntilItHitsTheCap() {
        ActorSubmitRetry retry = ActorSubmitRetry.of(5, Duration.ofMillis(1));
        assertEquals("第 1 次重试等 base", 1L, retry.backoffNanosForAttempt(1) / 1_000_000L);
        assertEquals("第 2 次翻倍", 2L, retry.backoffNanosForAttempt(2) / 1_000_000L);
        assertEquals("第 3 次再翻倍", 4L, retry.backoffNanosForAttempt(3) / 1_000_000L);
        assertEquals("第 4 次封顶在 base×8", 8L, retry.backoffNanosForAttempt(4) / 1_000_000L);
        assertEquals("超过封顶倍数后不再放大", 8L, retry.backoffNanosForAttempt(9) / 1_000_000L);
        assertEquals("非正次数不算等待", 0L, retry.backoffNanosForAttempt(0));
    }

    @Test
    public void noneMeansNoRetryAndZeroRetriesIsAlsoNone() {
        assertFalse("NONE 必须不重试（否则默认行为就变了）", ActorSubmitRetry.NONE.enabled());
        assertEquals(0, ActorSubmitRetry.NONE.maxRetries());
        assertSame("0 次重试就是 NONE 本身，避免两种「不重试」并存",
                ActorSubmitRetry.NONE, ActorSubmitRetry.of(0, Duration.ofMillis(5)));
    }

    @Test
    public void invalidConfigurationsFailLoudly() {
        assertRejected(-1, Duration.ofMillis(1), "负数次数");
        assertRejected(101, Duration.ofMillis(1), "超过上限的次数");
        assertRejected(1, Duration.ofMillis(-1), "负退避");
        assertRejected(1, Duration.ofMillis(1001), "过大退避（会变成阻塞式背压）");
        try {
            ActorSubmitRetry.of(1, null);
            fail("baseBackoff 为 null 必须抛");
        } catch (NullPointerException expected) {
            assertTrue(expected.getMessage().contains("baseBackoff"));
        }
    }

    /**
     * 重试耗尽：异常照旧抛出，但<b>耗时要能看出真的试过</b>（2 次重试 = 20ms + 40ms = 60ms）。
     */
    @Test
    public void exhaustedRetryStillThrowsAndSpendsTheBackoff() throws Exception {
        long subjectId = 910001L;
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try {
            RetryLane.submit(subjectId, () -> {
                started.countDown();
                awaitQuietly(release);
            });
            assertTrue("第 1 条任务没有开始执行（调度没起来？）", started.await(WAIT_SECONDS, TimeUnit.SECONDS));
            fillUntilRejected(subjectId);

            long beginNs = System.nanoTime();
            try {
                RetryLane.submit(subjectId, () -> { }, ActorSubmitRetry.of(2, Duration.ofMillis(20)));
                fail("邮箱已满且没有腾出空位，重试耗尽后必须抛出（不允许静默丢）");
            } catch (RejectedExecutionException expected) {
                assertTrue("异常消息必须能看出是「邮箱满」，实际：" + expected.getMessage(),
                        expected.getMessage() != null && expected.getMessage().contains("mailbox is full"));
            }
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - beginNs);
            assertTrue("重试 2 次至少要等 20+40=60ms，实际 " + elapsedMs + "ms"
                            + "（允许 5ms 抖动；明显更小说明退避没生效或根本没重试）",
                    elapsedMs >= 55L);
        } finally {
            release.countDown();
        }
    }

    /**
     * 重试成功：邮箱满时开始重试，期间另一线程放行执行位，提交最终被接受（不抛异常）。
     */
    @Test
    public void retrySucceedsOnceTheMailboxDrainsWithinTheWindow() throws Exception {
        long subjectId = 910002L;
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch acceptedRan = new CountDownLatch(1);
        AtomicReference<Throwable> unexpected = new AtomicReference<Throwable>();
        Thread drainer = new Thread(() -> {
            sleepQuietly(100L);
            release.countDown();
        }, "retry-test-drainer");
        try {
            RetryLane.submit(subjectId, () -> {
                started.countDown();
                awaitQuietly(release);
            });
            assertTrue("第 1 条任务没有开始执行（调度没起来？）", started.await(WAIT_SECONDS, TimeUnit.SECONDS));
            fillUntilRejected(subjectId);

            drainer.start();
            try {
                RetryLane.submit(subjectId, acceptedRan::countDown, ActorSubmitRetry.of(50, Duration.ofMillis(10)));
            } catch (RejectedExecutionException e) {
                unexpected.set(e);
            }
            assertNull("重试窗口内邮箱已腾空，提交不该失败：" + unexpected.get(), unexpected.get());
            assertTrue("重试后提交的那条必须真的被执行", acceptedRan.await(WAIT_SECONDS, TimeUnit.SECONDS));
        } finally {
            release.countDown();
            drainer.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS));
        }
    }

    /**
     * 一直提交到被拒为止。这样"满"是观测出来的，而不是假设一个容量数字
     * （邮箱还有溢出槽，容量与实际能塞几条并不一一对应）。
     */
    private static void fillUntilRejected(long subjectId) {
        AtomicInteger accepted = new AtomicInteger();
        for (int i = 0; i < 200_000; i++) {
            try {
                RetryLane.submit(subjectId, () -> { });
                accepted.incrementAndGet();
            } catch (RejectedExecutionException expected) {
                assertTrue("填满邮箱前至少该接受若干条，实际 " + accepted.get(), accepted.get() > 0);
                return;
            }
        }
        fail("提交 20 万次都没出现拒绝 —— 邮箱是无界的？");
    }

    private static void assertRejected(int maxRetries, Duration base, String why) {
        try {
            ActorSubmitRetry.of(maxRetries, base);
            fail("必须拒绝：" + why);
        } catch (IllegalArgumentException expected) {
            assertTrue("报错要说明是哪个参数错了：" + expected.getMessage(),
                    expected.getMessage().contains("maxRetries") || expected.getMessage().contains("baseBackoff"));
        }
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await(WAIT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
