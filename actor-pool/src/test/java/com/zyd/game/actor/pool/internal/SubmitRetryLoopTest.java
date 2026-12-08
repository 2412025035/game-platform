package com.zyd.game.actor.pool.internal;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.time.Duration;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Test;

import com.zyd.game.actor.pool.ActorSubmitRetry;

/**
 * <b>重试循环的三条判据</b>：重试次数、等待时长、以及对"不该重试的拒绝"不重试。
 *
 * <h2>为什么不走真实 runtime</h2>
 * 走真实 runtime 造"满队列"既慢又依赖调度时序，而这里要钉的是循环本身的算术与分支。
 * 端到端那条（入口模板 → 门面 → 运行时）由 {@code ActorSubmitRetryTest} 负责 ——
 * 两者分工：这里验"循环对不对"，那里验"接上线没有"。
 *
 * <h2>敏感性验证（1:1）</h2>
 * 把 {@code retried >= retry.maxRetries()} 改成 {@code >} → 次数断言失败；
 * 把 {@code backoffNanosForAttempt(retried)} 换成常量 → 等待下界断言失败；
 * 把 {@code catch (MailboxFullException …)} 改成 {@code catch (RejectedExecutionException …)}
 * → "不该重试"那条失败。
 */
public class SubmitRetryLoopTest {

    @Test
    public void retriesExactlyMaxRetriesThenRethrowsTheSameRejection() {
        ActorSubmitRetry retry = ActorSubmitRetry.of(3, Duration.ZERO);
        AtomicInteger attempts = new AtomicInteger();
        MailboxFullException thrown = new MailboxFullException("Actor mailbox is full, actorId=x, mailboxCapacity=1");

        try {
            SubmitRetryLoop.run(retry, () -> {
                attempts.incrementAndGet();
                throw thrown;
            });
            fail("重试耗尽后必须抛出");
        } catch (RejectedExecutionException e) {
            assertSame("抛出的必须是最后一次那个异常实例（消息与不重试时逐字一致）", thrown, e);
        }
        assertEquals("首次提交 + 3 次重试 = 4 次", 4, attempts.get());
    }

    @Test
    public void succeedsOnTheNthAttemptWithoutThrowing() {
        ActorSubmitRetry retry = ActorSubmitRetry.of(5, Duration.ZERO);
        AtomicInteger attempts = new AtomicInteger();

        SubmitRetryLoop.run(retry, () -> {
            if (attempts.incrementAndGet() < 3) {
                throw new MailboxFullException("Actor mailbox is full, actorId=x, mailboxCapacity=1");
            }
        });

        assertEquals("第 3 次成功，就不该继续重试", 3, attempts.get());
    }

    /**
     * 不该重试的两类：runtime 已关闭、邮箱持续被回收 —— 它们都不是 {@link MailboxFullException}。
     */
    @Test
    public void doesNotRetryOtherRejections() {
        ActorSubmitRetry retry = ActorSubmitRetry.of(5, Duration.ofMillis(50));
        AtomicInteger attempts = new AtomicInteger();

        try {
            SubmitRetryLoop.run(retry, () -> {
                attempts.incrementAndGet();
                throw new RejectedExecutionException("Actor runtime is closed");
            });
            fail("必须原样抛出");
        } catch (RejectedExecutionException expected) {
            assertTrue(expected.getMessage().contains("closed"));
        }
        assertEquals("已关闭这类拒绝再等也不会变，必须只试一次", 1, attempts.get());
    }

    @Test
    public void waitsAtLeastTheScheduledBackoff() {
        ActorSubmitRetry retry = ActorSubmitRetry.of(2, Duration.ofMillis(20));
        long beginNs = System.nanoTime();

        try {
            SubmitRetryLoop.run(retry, () -> {
                throw new MailboxFullException("Actor mailbox is full, actorId=x, mailboxCapacity=1");
            });
            fail("必须抛出");
        } catch (RejectedExecutionException expected) {
            // 预期路径
        }

        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - beginNs);
        assertTrue("2 次重试的退避是 20+40=60ms，实际 " + elapsedMs + "ms（允许 5ms 抖动："
                        + "parkNanos 只保证不早于给定纳秒，但毫秒截断与时钟粒度会在边界上抖）",
                elapsedMs >= 55L);
    }

    /**
     * 中断要能立刻结束重试：{@code parkNanos} 在中断时提前返回，这里不能把它当成"等到了"再试一次。
     */
    @Test
    public void interruptionStopsRetryingInsteadOfBurningAttempts() {
        ActorSubmitRetry retry = ActorSubmitRetry.of(10, Duration.ofSeconds(1));
        AtomicInteger attempts = new AtomicInteger();
        Thread.currentThread().interrupt();
        try {
            SubmitRetryLoop.run(retry, () -> {
                attempts.incrementAndGet();
                throw new MailboxFullException("Actor mailbox is full, actorId=x, mailboxCapacity=1");
            });
            fail("必须抛出");
        } catch (RejectedExecutionException expected) {
            assertTrue("中断标志必须保留（否则调用方无法感知自己被要求停下）", Thread.currentThread().isInterrupted());
        } finally {
            // 清掉中断标志，避免污染同一线程上的后续用例。
            Thread.interrupted();
        }
        assertEquals("被中断后不该再重试", 1, attempts.get());
    }
}
