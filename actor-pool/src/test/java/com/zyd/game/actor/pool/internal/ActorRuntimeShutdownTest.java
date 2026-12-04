package com.zyd.game.actor.pool.internal;

import com.zyd.game.actor.pool.ActorMessage;
import com.zyd.game.actor.pool.ActorShutdownDisposition;
import com.zyd.game.actor.pool.ActorTask;

import org.junit.After;
import org.junit.Test;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * 关闭语义回归：必须消费的任务要排空、可丢弃消息要丢弃、关闭后提交要快速失败。
 */
public class ActorRuntimeShutdownTest {
    private ActorRuntime runtime;

    @After
    public void tearDown() {
        ActorRuntimeTestSupport.shutdownQuietly(runtime);
        runtime = null;
    }

    /**
     * 同一 actor 上：耗时较长的“必须消费”任务 + 紧随其后的“可丢弃”消息。
     * 关闭时前者必须执行完，后者必须被丢弃且其 future 不能悬挂。
     */
    @Test(timeout = 60_000L)
    public void shouldDrainMustConsumeAndDropDiscardablePending() throws Exception {
        runtime = ActorRuntimeTestSupport.newInMemoryRuntime(4, 64, 64, 64);

        CountDownLatch mustConsumeRan = new CountDownLatch(1);
        AtomicBoolean discardableRan = new AtomicBoolean(false);

        runtime.submit("shutdown:test:1", (ActorTask) () -> {
            ActorRuntimeTestSupport.sleepMillisUninterruptibly(400L);
            mustConsumeRan.countDown();
        });
        CompletableFuture<Integer> discarded = runtime.submit("shutdown:test:1", new ActorMessage<Integer>() {
            @Override
            public Integer execute() {
                discardableRan.set(true);
                return 0;
            }

            @Override
            public ActorShutdownDisposition shutdownDisposition() {
                return ActorShutdownDisposition.DISCARD_ON_SHUTDOWN;
            }
        });

        runtime.shutdownGracefully(5_000L);

        assertTrue("必须消费的任务应在关闭前排空", mustConsumeRan.await(0L, TimeUnit.MILLISECONDS));
        assertFalse("可丢弃消息不应在关闭阶段执行", discardableRan.get());
        assertTrue("被丢弃消息的 future 必须以异常结束，调用方不能悬挂", discarded.isCompletedExceptionally());
    }

    /**
     * 关闭后提交：无返回值任务抛 RejectedExecutionException，有返回值消息返回异常 future。
     */
    @Test(timeout = 30_000L)
    public void shouldRejectSubmitAfterShutdown() {
        runtime = ActorRuntimeTestSupport.newInMemoryRuntime(4, 64, 64, 64);
        runtime.shutdownGracefully(1_000L);

        try {
            runtime.submit("shutdown:test:2", (ActorTask) () -> {
            });
            fail("关闭后提交无返回值任务必须抛 RejectedExecutionException");
        } catch (RejectedExecutionException expected) {
            // 预期路径
        }

        CompletableFuture<Integer> message = runtime.submit("shutdown:test:2", (ActorMessage<Integer>) () -> 1);
        assertTrue("关闭后提交有返回值消息必须以异常结束", message.isCompletedExceptionally());
    }

    /**
     * 关闭后必须摘除邮箱索引：邮箱的队列已排空、actor 已 detach，留着只是空壳
     * （2 万 actor 约 4~6MB）；同时验证"关闭后的提交仍然干净失败"（不会因索引被清而 NPE 或悬挂）。
     */    @Test(timeout = 30_000L)
    public void shouldClearMailboxIndexOnShutdown() {
        runtime = ActorRuntimeTestSupport.newInMemoryRuntime(4, 64, 64, 64);
        runtime.submit("shutdown:test:3", (ActorTask) () -> {
        });
        Map<String, Object> mailboxes = ActorRuntimeTestSupport.mailboxMapOf(runtime);
        assertFalse("预热后索引不应为空", mailboxes.isEmpty());

        runtime.shutdownGracefully(1_000L);

        assertTrue("关闭后必须清空邮箱索引", mailboxes.isEmpty());

        CompletableFuture<Integer> afterShutdown =
                runtime.submit("shutdown:test:3", (ActorMessage<Integer>) () -> 1);
        assertTrue("关闭后提交仍必须干净失败（异常完成 future）", afterShutdown.isCompletedExceptionally());
        try {
            runtime.submit("shutdown:test:3", (ActorTask) () -> {
            });
            fail("关闭后提交无返回值任务必须抛 RejectedExecutionException");
        } catch (RejectedExecutionException expected) {
            // 预期路径
        }
        assertTrue("竞态提交不得把索引重新撑起来（active=false 会立即失败该消息）",
                mailboxes.isEmpty() || mailboxes.size() == 1);
    }

    /**
     * 单测/短生命周期场景可以用 try-with-resources 保证释放（这也是实现 {@code AutoCloseable} 的用途）；
     * 生产不要这么用（长生命周期 + 关闭不可逆 + 会阻塞到默认超时），见 {@code ActorRuntime#close()} 的说明。
     */
    @Test(timeout = 30_000L)
    public void shouldSupportTryWithResourcesForShortLivedRuntime() {
        ActorRuntime local;
        try (ActorRuntime runtime = ActorRuntime.create(
                ActorRuntimeTestSupport.inMemorySettings(2, 16, 32))) {
            local = runtime;
            CompletableFuture<Integer> result = runtime.submit("trywithresources:test:1", (ActorMessage<Integer>) () -> 5);
            assertFalse("块内应正常可用", isShutdown(local));
            try {
                assertEquals("块内消息应正常执行", 5, result.get(5, TimeUnit.SECONDS).intValue());
            } catch (Exception e) {
                fail("块内消息执行失败: " + e);
            }
        }

        assertTrue("离开 try-with-resources 作用域后必须已关闭", isShutdown(local));
        CompletableFuture<Integer> afterClose = local.submit("trywithresources:test:1", (ActorMessage<Integer>) () -> 6);
        assertTrue("关闭后的提交必须以异常结束", afterClose.isCompletedExceptionally());
    }

    /**
     * Phase 1 · 任务 1.3：已越过 {@code closed()} 检查、持有旧邮箱引用的在途提交，不能留下永久悬挂的 future。
     * <p>
     * 复现的竞态（确定版，不靠概率）：某邮箱仍在执行一条长消息（{@code running==true}）时关服强制收敛；
     * 与此同时一个提交线程已越过 {@code runtime.closed()} 检查、手里攥着这个旧邮箱。原实现的
     * {@code forceShutdown} 只清空队列、不置 {@code retired}，于是这条消息被塞进队列后
     * {@code requestSchedule} 看到 {@code running==true} 直接返回 —— 既不执行也不 fail，future 永久悬挂。
     * <p>
     * 修复后 {@code forceShutdown} 持锁把邮箱标记 retired，这个「迟到的提交」在 {@code offer}
     * 里直接得到 {@code RETIRED}（换新邮箱也不行，runtime 已停）或 {@code CLOSED}，不会悬挂。
     */
    @Test(timeout = 60_000L)
    public void shouldFailInFlightSubmitsRacingWithShutdownInsteadOfHanging() throws Exception {
        runtime = ActorRuntimeTestSupport.newInMemoryRuntime(4, 64, 64, 256);
        String actorId = "shutdownrace:test:1";

        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        runtime.submit(actorId, (ActorTask) () -> {
            entered.countDown();
            try {
                release.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        assertTrue("长消息应开始执行（此后邮箱 running==true）", entered.await(10, TimeUnit.SECONDS));

        Object mailbox = ActorRuntimeTestSupport.mailboxMapOf(runtime).get(actorId);
        assertTrue("邮箱应已创建", mailbox != null);

        try {
            // 关服：长消息仍在执行，等待超时后强制收敛。
            runtime.shutdownGracefully(1_000L);

            // 模拟「已越过 closed() 检查、持有旧邮箱引用」的迟到提交。
            Object result = ActorRuntimeTestSupport.submitViaMailbox(mailbox, (ActorMessage<Integer>) () -> 2);

            if (result instanceof CompletableFuture<?> future) {
                try {
                    // 正常完成或异常完成都算「已收敛」；只有超时（悬挂）才是缺陷。
                    future.get(5, TimeUnit.SECONDS);
                } catch (ExecutionException | java.util.concurrent.CancellationException expected) {
                    // 预期：被关闭/回收快速拒绝，但 must complete。
                }
                // TimeoutException 不捕获 → 直接让用例失败（这正是"悬挂"的表现）。
            }
            // result == null 表示邮箱已被 retired 快速拒绝，同样是"没有悬挂"。
        } finally {
            release.countDown();
        }
    }

    private static boolean isShutdown(ActorRuntime runtime) {
        try {
            java.lang.reflect.Method method = ActorRuntime.class.getDeclaredMethod("isShutdown");
            method.setAccessible(true);
            return (Boolean) method.invoke(runtime);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("读取 isShutdown 失败", e);
        }
    }
}
