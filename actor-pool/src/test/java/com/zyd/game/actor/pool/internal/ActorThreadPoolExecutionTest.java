package com.zyd.game.actor.pool.internal;

import com.zyd.game.actor.pool.ActorRuntimeConfigTestAccess;

import com.zyd.game.actor.pool.ActorKey;
import com.zyd.game.actor.pool.ActorMessageLevel;
import com.zyd.game.actor.pool.ActorRuntimeConfig;
import com.zyd.game.actor.pool.ActorRuntimeProfile;
import com.zyd.game.actor.pool.ActorShutdownDisposition;

import org.junit.Test;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * 「本包是线程池版」这件事本身的回归。
 * <p>
 * 本包与 {@code com.zyd.game.actor}（虚拟线程版，模块 actor-virtual）的<b>唯一</b>实质差异就是
 * mailbox 的执行载体，所以这条差异必须有独立用例守住 —— 它不像业务逻辑那样有天然的行为断言，
 * 一旦有人把 {@link ActorControlPlane} 改回虚拟线程、或把窗口封顶删掉，
 * 其余 100 多条用例<b>照样全绿</b>（业务语义没变），而"线程池版"这个前提已经没了。
 * <p>
 * 本类守住四件事：
 * <ul>
 *   <li>mailbox 真的跑在<b>平台线程</b>上（端到端：提交一条消息，在消息体里读当前线程）；</li>
 *   <li>窗口被 {@code Common.sharedWorkerPoolSize} 封顶（纯函数 + 两个档位的端到端不变量）；</li>
 *   <li>池参数从配置读得到、且与 {@link ActorControlPlane} 读到的值一致；</li>
 *   <li>非法池参数在加载期快速失败（0 会让所有 mailbox 无法执行，属于"静默停摆"）。</li>
 * </ul>
 */
public class ActorThreadPoolExecutionTest {

    /**
     * 端到端：mailbox 必须跑在<b>平台线程</b>上。
     * <p>
     * 为什么走真实提交路径而不是断言某个字段：断言字段的话，"执行器被换成虚拟线程"
     * 这类改动不会让它失败（字段可能仍在、只是不再被用）。这里读的是消息体执行时的
     * {@code Thread.currentThread()}，是执行载体本身。
     * <p>
     * 线程名一并断言：它同时守住"共享工作池而不是每 runtime 一个池"这个结构
     * （名字前缀 {@code actor-worker-shared-} 由 {@link ActorControlPlane} 的工厂给出）。
     */
    @Test(timeout = 30_000L)
    public void shouldRunMailboxOnSharedPlatformWorkerThread() throws Exception {
        ActorRuntime runtime = ActorRuntimeFactory.createRuntime(ActorRuntimeProfile.GLOBAL);
        try {
            CompletableFuture<Thread> executedOn = new CompletableFuture<>();
            runtime.submit(
                    ActorKey.of("threadtest", "probe", 1L).encode(),
                    () -> executedOn.complete(Thread.currentThread()),
                    ActorMessageLevel.CRITICAL,
                    ActorShutdownDisposition.MUST_CONSUME
            );
            Thread worker = executedOn.get(ActorRuntimeTestSupport.MESSAGE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            assertFalse("mailbox 必须跑在平台线程上（本包是线程池版），实际=" + worker,
                    worker.isVirtual());
            assertTrue("工作线程名应带 actor-worker-shared 前缀，实际=" + worker.getName(),
                    worker.getName().startsWith("actor-worker-shared-"));
        } finally {
            ActorRuntimeTestSupport.shutdownQuietly(runtime);
        }
    }

    /**
     * 纯函数口径：窗口封顶。
     * <p>
     * 为什么必须封顶：一个正在运行的 mailbox 占住一个平台线程，窗口大于池大小时，
     * 多出来的窗口许可会被"池队列里还没开始跑的" mailbox 占住 ——
     * 它们既没在跑、又占着名额，结果是延迟涨、窗口语义失真。
     */
    @Test
    public void shouldCapWindowBySharedWorkerPoolSize() {
        assertEquals("请求值小于池大小时原样保留", 64, ActorRuntimeFactory.capToWorkerPool(64, 512));
        assertEquals("请求值等于池大小时原样保留", 512, ActorRuntimeFactory.capToWorkerPool(512, 512));
        assertEquals("请求值大于池大小时截到池大小", 512, ActorRuntimeFactory.capToWorkerPool(4096, 512));
        assertEquals("池大小非法（0）时至少保留 1，不能让窗口退化为 0",
                1, ActorRuntimeFactory.capToWorkerPool(4096, 0));
        assertEquals("请求值非法（0）时至少保留 1", 1, ActorRuntimeFactory.capToWorkerPool(0, 512));
    }

    /**
     * 两个档位的实际窗口都必须满足"不超过池大小、至少为 1"。
     * <p>
     * 走 {@link ActorRuntimeFactory#resolveWindow} 而不是自己拼公式：那是唯一入口，
     * 自己拼一遍就等于把"校验用的窗口"与"runtime 实际窗口"分成两处（必然会漂移）。
     */
    @Test
    public void resolvedWindowNeverExceedsWorkerPool() {
        int poolSize = ActorControlPlane.mailboxPoolSize();
        for (ActorRuntimeProfile profile : ActorRuntimeProfile.values()) {
            int window = ActorRuntimeFactory.resolveWindow(
                    ActorRuntimeConfig.getInstance().profileConfig(profile),
                    Runtime.getRuntime().availableProcessors());
            assertTrue("窗口必须被工作池大小封顶: profile=" + profile + ", window=" + window
                            + ", pool=" + poolSize,
                    window <= poolSize);
            assertTrue("窗口至少为 1: profile=" + profile, window >= 1);
        }
    }

    /**
     * 池参数必须从配置读得到，且 {@link ActorControlPlane} 与配置读到的是同一个值。
     * <p>
     * 后者不是多余的：{@code ActorControlPlane} 是类初始化时读一次配置的静态单例，
     * 与配置对象之间没有编译期约束 —— 一旦有人改成"另一条解析路径"，
     * 窗口会按一个值封顶、池按另一个值创建，而两边都不报错。
     */
    @Test
    public void shouldReadWorkerPoolConfig() {
        ActorRuntimeConfig config = ActorRuntimeConfig.getInstance();
        assertTrue("sharedWorkerPoolSize 必须 >= 1，实际=" + config.sharedWorkerPoolSize(),
                config.sharedWorkerPoolSize() >= 1);
        assertTrue("sharedWorkerQueueCapacity 必须 >= 1，实际=" + config.sharedWorkerQueueCapacity(),
                config.sharedWorkerQueueCapacity() >= 1);
        assertEquals("ActorControlPlane 读到的池大小必须与配置一致",
                config.sharedWorkerPoolSize(), ActorControlPlane.mailboxPoolSize());
    }

    /**
     * 非法池参数必须快速失败。
     * <p>
     * 池大小 0 的现象是"提交成功、消息入队、永远不跑"—— 整个服务静默停摆，
     * 所以宁可启动期报错也不要静默兜底成 1。
     * 队列容量 0 会让有界队列退化成 {@code SynchronousQueue} 语义（池满即立刻 CallerRuns），
     * 把业务塞回 dispatcher 线程执行，同样不是使用者想要的。
     */
    @Test
    public void shouldRejectInvalidWorkerPoolConfig() {
        expectIllegalState(() -> ActorRuntimeConfigTestAccess.validateSharedWorkerPoolSize(0),
                "sharedWorkerPoolSize=0 必须被拒绝");
        expectIllegalState(() -> ActorRuntimeConfigTestAccess.validateSharedWorkerPoolSize(-1),
                "sharedWorkerPoolSize 负数必须被拒绝");
        ActorRuntimeConfigTestAccess.validateSharedWorkerPoolSize(1);

        expectIllegalState(() -> ActorRuntimeConfigTestAccess.validateSharedWorkerQueueCapacity(0),
                "sharedWorkerQueueCapacity=0 必须被拒绝");
        expectIllegalState(() -> ActorRuntimeConfigTestAccess.validateSharedWorkerQueueCapacity(-8),
                "sharedWorkerQueueCapacity 负数必须被拒绝");
        ActorRuntimeConfigTestAccess.validateSharedWorkerQueueCapacity(1);
    }

    private static void expectIllegalState(Runnable action, String message) {
        try {
            action.run();
            fail(message);
        } catch (IllegalStateException expected) {
            // 预期路径
        }
    }
}
