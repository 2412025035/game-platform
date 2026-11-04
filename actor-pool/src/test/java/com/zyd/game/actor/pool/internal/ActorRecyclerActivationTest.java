package com.zyd.game.actor.pool.internal;

import com.zyd.game.actor.pool.ActorIdleTimeoutPolicy;
import com.zyd.game.actor.pool.ActorLifecyclePolicy;
import com.zyd.game.actor.pool.ActorMailboxConfig;
import com.zyd.game.actor.pool.ActorTask;
import com.zyd.game.actor.pool.ModuleActorEntry;

import org.junit.After;
import org.junit.Test;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * 回收线程的<b>按需启动</b>回归。
 * <p>
 * 缺陷（修复前）：{@code shouldStartRecyclerThread()} 只看"runtime 默认生命周期策略 + 触发策略"，
 * 于是当 XML 默认是 {@code ALWAYS_ALIVE} 且触发策略不含数量/压力通道时，回收线程根本不启动。
 * 此时业务通过 {@code ModuleActorEntry#mailboxLifecyclePolicyOf} 给某个 actor 单独指定
 * {@code IDLE_*} 策略 —— <b>这个策略会被静默忽略</b>：邮箱永远不会被回收
 * （既丢掉了业务明确表达的意图，也让"按 actor 定制回收"这个对外 API 形同虚设）。
 * <p>
 * 契约（修复后）：只要<b>有邮箱自己要求回收</b>，回收线程就必须按需启动并生效。
 */
public class ActorRecyclerActivationTest {
    private ActorRuntime runtime;

    @After
    public void tearDown() {
        ActorRuntimeTestSupport.shutdownQuietly(runtime);
        runtime = null;
    }

    /**
     * runtime 默认不回收、触发策略也没有数量/压力通道 —— 但该 actor 自己要求"空闲 1ms 可回收"。
     */
    @Test(timeout = 60_000L)
    public void shouldStartRecyclerWhenMailboxOverridesLifecyclePolicy() throws Exception {
        runtime = ActorRuntime.create(new ActorRuntimeSettings(
                4,
                64,
                256,
                64,
                ActorLifecyclePolicy.ALWAYS_ALIVE,
                ActorRuntimeDefaults.MIN_MAILBOX_RECYCLER_CHECK_MS,
                ActorRecycleTriggerPolicy.fixedIntervalOnly()
        ));
        // 单 actor 覆盖：这个 actor 空闲即可回收（业务用 mailboxLifecyclePolicyOf 表达同样意图）
        runtime.setMailboxConfigResolver(actorId -> new ActorMailboxConfig(
                new ActorIdleTimeoutPolicy("per-actor-idle-1ms", Duration.ofMillis(1)),
                1024,
                null,
                null
        ));

        String actorId = "recycleractivation:test:1";
        runtime.submit(actorId, (ActorTask) () -> {
        });
        Map<String, Object> mailboxes = ActorRuntimeTestSupport.mailboxMapOf(runtime);
        assertNotNull("预热后邮箱应存在", waitForMailbox(mailboxes, actorId));

        assertTrue("per-actor 的回收策略必须生效（否则该覆盖是静默无效的）",
                waitUntilRemoved(mailboxes, actorId, 10L));
    }

    /**
     * 对照组：没有邮箱要求回收、也没有数量/压力通道时，不启动回收线程（零额外开销）。
     */
    @Test(timeout = 60_000L)
    public void shouldNotStartRecyclerWhenNothingNeedsIt() throws Exception {
        runtime = ActorRuntime.create(new ActorRuntimeSettings(
                4,
                64,
                256,
                64,
                ActorLifecyclePolicy.ALWAYS_ALIVE,
                ActorRuntimeDefaults.MIN_MAILBOX_RECYCLER_CHECK_MS,
                ActorRecycleTriggerPolicy.fixedIntervalOnly()
        ));

        String actorId = "recycleractivation:test:2";
        runtime.submit(actorId, (ActorTask) () -> {
        });
        Map<String, Object> mailboxes = ActorRuntimeTestSupport.mailboxMapOf(runtime);
        assertNotNull("预热后邮箱应存在", waitForMailbox(mailboxes, actorId));

        // 等一个扫描周期：不该被回收（ALWAYS_ALIVE）
        ActorRuntimeTestSupport.sleepMillisUninterruptibly(2_000L);
        assertTrue("ALWAYS_ALIVE 的邮箱不得被回收", mailboxes.containsKey(actorId));
    }

    private static Object waitForMailbox(Map<String, Object> mailboxes, String actorId) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5L);
        while (System.nanoTime() < deadline) {
            Object mailbox = mailboxes.get(actorId);
            if (mailbox != null) {
                return mailbox;
            }
            ActorRuntimeTestSupport.sleepMillisUninterruptibly(20L);
        }
        return null;
    }

    private static boolean waitUntilRemoved(Map<String, Object> mailboxes, String actorId, long seconds) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (System.nanoTime() < deadline) {
            if (!mailboxes.containsKey(actorId)) {
                return true;
            }
            ActorRuntimeTestSupport.sleepMillisUninterruptibly(50L);
        }
        return false;
    }
}
