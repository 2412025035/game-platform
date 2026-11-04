package com.zyd.game.actor.pool.internal;

import com.zyd.game.actor.pool.ActorMessage;
import com.zyd.game.actor.pool.ActorShutdownDisposition;
import com.zyd.game.actor.pool.ActorTask;

import org.junit.After;
import org.junit.Test;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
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
