package com.zyd.game.actor.pool.internal;

import com.zyd.game.actor.pool.ActorMessage;

import org.junit.After;
import org.junit.Test;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * dispatcher"把 mailbox 交给执行线程"失败时的两条收尾路径回归。
 * <p>
 * 缺陷背景：
 * <ul>
 *   <li>只捕获 {@code RuntimeException}：创建虚拟线程失败可能抛 {@code Error}，
 *       漏掉会导致<b>并发许可永久泄漏 + 邮箱 running 永远为 true</b>（消息不执行、也永不回收）；</li>
 *   <li>持续失败时无条件"重新入队"：ready 队列始终非空 → {@code pollFirst} 立即返回 → 高频自旋，
 *       消息既不会执行也不会失败，调用方永远等不到结果。</li>
 * </ul>
 * 契约（修复后）：无论失败原因是什么，都要归还许可、复位调度标记；连续失败超过容忍次数时，
 * 让该邮箱的待处理消息<b>快速失败</b>（调用方能拿到异常）而不是静默悬挂。
 */
public class ActorScheduleFailureTest {
    private ActorRuntime runtime;

    @After
    public void tearDown() {
        ActorRuntimeTestSupport.shutdownQuietly(runtime);
        runtime = null;
    }

    /**
     * 执行器抛 RuntimeException（如 RejectedExecutionException）：重试耗尽后消息必须快速失败。
     */
    @Test(timeout = 60_000L)
    public void shouldFailPendingMessagesWhenExecutorKeepsRejecting() {
        runtime = ActorRuntimeTestSupport.newRuntimeWithMailboxExecutor(
                4, 64, alwaysThrowing(new RejectedExecutionException("test-reject")));

        String actorId = "schedulefailure:test:1";
        CompletableFuture<Integer> future = runtime.submit(actorId, (ActorMessage<Integer>) () -> 1);

        assertTrue("持续被拒绝时必须让调用方拿到异常，而不是无限自旋等待", waitCompletedExceptionally(future, 20L));
        assertPermitsReturnedTo(4);
        String state = ActorRuntimeTestSupport.describeMailbox(ActorRuntimeTestSupport.mailboxMapOf(runtime).get(actorId));
        assertTrue("邮箱不得被卡在 running=true：" + state, state.contains("running=false"));
        // 观测面拆成协作者后，这条计数走的是"runtime → 观测面"的转发路径：
        // 转发一旦漏掉，现象是快照里 scheduleFailures 恒为 0，而执行器明明在失败（线上才看得出来）。
        assertTrue("执行器持续失败必须计入运行态快照，实际=" + runtime.stats().scheduleFailures(),
                runtime.stats().scheduleFailures() > 0L);
    }

    /**
     * 执行器抛 Error（如创建线程时 OOM）：同样要归还许可、复位标记、让消息快速失败。
     */
    @Test(timeout = 60_000L)
    public void shouldRecoverWhenExecutorThrowsError() {
        runtime = ActorRuntimeTestSupport.newRuntimeWithMailboxExecutor(
                4, 64, alwaysThrowing(new OutOfMemoryError("test-oom")));

        String actorId = "schedulefailure:test:2";
        CompletableFuture<Integer> future = runtime.submit(actorId, (ActorMessage<Integer>) () -> 1);

        assertTrue("抛 Error 时同样不能让消息悬挂", waitCompletedExceptionally(future, 20L));
        assertPermitsReturnedTo(4);
        String state = ActorRuntimeTestSupport.describeMailbox(ActorRuntimeTestSupport.mailboxMapOf(runtime).get(actorId));
        assertTrue("邮箱不得被卡在 running=true：" + state, state.contains("running=false"));
        assertTrue("抛 Error 的失败同样要计入快照，实际=" + runtime.stats().scheduleFailures(),
                runtime.stats().scheduleFailures() > 0L);
    }

    /**
     * 偶发失败（少于容忍次数）后恢复正常：消息最终仍必须被执行，不能因一次失败就丢弃。
     */
    @Test(timeout = 60_000L)
    public void shouldDeliverMessageAfterTransientScheduleFailure() throws Exception {
        runtime = ActorRuntimeTestSupport.newRuntimeWithMailboxExecutor(4, 64, failingFirst(2));

        String actorId = "schedulefailure:test:3";
        CompletableFuture<Integer> future = runtime.submit(actorId, (ActorMessage<Integer>) () -> 42);

        assertEquals("偶发失败必须自愈：消息最终要被执行",
                42, future.get(20L, TimeUnit.SECONDS).intValue());
        assertPermitsReturnedTo(4);
    }

    /**
     * 等并发许可归还到 {@code expected}，再断言「没有泄漏」。
     *
     * <p><b>为什么不能直接读</b>：{@code permits.release()} 在 {@code runMailbox} 的 {@code finally} 里，
     * 也就是<b>消息执行完、future 已完成后</b>才执行。所以「future 已完成」不等于「许可已还」——
     * 立刻读会读到还少一个的中间态。实测：全聚合满载构建里
     * {@code expected:<4> but was:<3>}（2026-11-13，单独跑 4/4 全绿）。
     *
     * <p>等待<b>不会削弱</b>断言：真泄漏的话它永远回不到 {@code expected}，20 秒后照样失败，
     * 而失败信息里带着当时的实际值。这与 {@code ActorPassivationSemanticsTest} 的处置同一套路
     * （见本模块 {@code copilot-instructions.md} 的「构造上的竞态」一节）。
     */
    private void assertPermitsReturnedTo(int expected) {
        int actual = ActorRuntimeTestSupport.availablePermitsOf(runtime);
        assertTrue("并发许可的归还在消息结束之后，必须等它回来：等 20 秒仍是 " + actual
                + "（期望 " + expected + "）= 许可泄漏",
                ActorRuntimeTestSupport.waitUntil(
                        () -> ActorRuntimeTestSupport.availablePermitsOf(runtime) == expected, 20L));
    }

    private ActorRuntime newRuntime() {
        return ActorRuntimeTestSupport.newInMemoryRuntime(4, 32, 64, 64);
    }

    /**
     * 永远抛指定 Throwable 的执行器（模拟"执行器彻底不可用"）。
     */
    private static ExecutorService alwaysThrowing(Throwable throwable) {
        return new AbstractFailingExecutor() {
            @Override
            public void execute(Runnable command) {
                throwAsUnchecked(throwable);
            }
        };
    }

    /**
     * 前 {@code failures} 次抛异常、之后真正执行的执行器（模拟"偶发失败后恢复"）。
     */
    private static ExecutorService failingFirst(int failures) {
        ExecutorService delegate = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
        return new AbstractFailingExecutor() {
            private int remaining = failures;

            @Override
            public void execute(Runnable command) {
                synchronized (this) {
                    if (remaining > 0) {
                        remaining--;
                        throwAsUnchecked(new RejectedExecutionException("test-transient"));
                    }
                }
                delegate.execute(command);
            }
        };
    }

    @SuppressWarnings("unchecked")
    private static <T extends Throwable> void throwAsUnchecked(Throwable throwable) throws T {
        throw (T) throwable;
    }

    /**
     * 只实现 {@code execute} 的执行器基类：其余方法不会被 runtime 调用（仅 dispatcher 提交用它）。
     */
    private abstract static class AbstractFailingExecutor implements ExecutorService {
        @Override
        public void shutdown() {
        }

        @Override
        public java.util.List<Runnable> shutdownNow() {
            return java.util.List.of();
        }

        @Override
        public boolean isShutdown() {
            return false;
        }

        @Override
        public boolean isTerminated() {
            return false;
        }

        @Override
        public boolean awaitTermination(long timeout, TimeUnit unit) {
            return true;
        }

        @Override
        public <T> java.util.concurrent.Future<T> submit(java.util.concurrent.Callable<T> task) {
            throw new UnsupportedOperationException();
        }

        @Override
        public <T> java.util.concurrent.Future<T> submit(Runnable task, T result) {
            throw new UnsupportedOperationException();
        }

        @Override
        public java.util.concurrent.Future<?> submit(Runnable task) {
            throw new UnsupportedOperationException();
        }

        @Override
        public <T> java.util.List<java.util.concurrent.Future<T>> invokeAll(
                java.util.Collection<? extends java.util.concurrent.Callable<T>> tasks) {
            throw new UnsupportedOperationException();
        }

        @Override
        public <T> java.util.List<java.util.concurrent.Future<T>> invokeAll(
                java.util.Collection<? extends java.util.concurrent.Callable<T>> tasks, long timeout, TimeUnit unit) {
            throw new UnsupportedOperationException();
        }

        @Override
        public <T> T invokeAny(java.util.Collection<? extends java.util.concurrent.Callable<T>> tasks) {
            throw new UnsupportedOperationException();
        }

        @Override
        public <T> T invokeAny(java.util.Collection<? extends java.util.concurrent.Callable<T>> tasks,
                               long timeout, TimeUnit unit) {
            throw new UnsupportedOperationException();
        }
    }

    private static boolean waitCompletedExceptionally(CompletableFuture<?> future, long seconds) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (System.nanoTime() < deadline) {
            if (future.isCompletedExceptionally()) {
                return true;
            }
            ActorRuntimeTestSupport.sleepMillisUninterruptibly(20L);
        }
        return future.isCompletedExceptionally();
    }

}
