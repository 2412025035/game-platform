package com.zyd.game.actor.pool.internal;

import com.zyd.game.actor.pool.ActorKey;
import com.zyd.game.actor.pool.ActorRuntimeProfile;
import com.zyd.game.actor.pool.ModuleActorEntry;

import org.junit.Test;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNotNull;

/**
 * "runtime 不可重启"的修复回归：<b>不重启 runtime，而是换一个实例</b>。
 * <p>
 * 关闭后的 runtime 是终态（dispatcher executor 已 {@code shutdownNow}、标志位已置位，不可逆），
 * 因此 {@code ActorManager} 在发现映射里的 runtime 已关闭时会重建一个新实例接管该档位：
 * <ul>
 *   <li>业务侧无需感知（提交照样成功）；</li>
 *   <li>不需要复位任何内部状态（换实例天然干净）；</li>
 *   <li>语义代价明确：重建后邮箱与 actor 实例为空，有状态 actor 的状态由关闭流程的 passivation 负责落库。</li>
 * </ul>
 * 本用例只关闭 <b>GLOBAL</b> 档位（用反射拿到实例后 close），避免影响同 JVM 里其它用例的 SWORN 档位。
 */
public class ActorManagerRuntimeRebuildTest {
    private static final String MODULE = "actortest-runtime-rebuild";

    @Test(timeout = 60_000L)
    public void shouldRebuildRuntimeAfterItWasClosed() throws Exception {
        RebuildEntry entry = new RebuildEntry();
        Map<ActorRuntimeProfile, ActorRuntime> runtimes = ActorRuntimeTestSupport.runtimesOf(ActorManager.INSTANCE);
        ActorRuntime before = runtimes.get(ActorRuntimeProfile.GLOBAL);
        assertNotNull("入口构造时应已创建 GLOBAL 档位 runtime", before);

        // 关闭该档位 runtime（模拟"运行期把档位关了"或某个测试/运维动作关过它）
        before.close();
        assertEquals("关闭后必须能自报状态", true, isShutdown(before));

        // 再次提交：Manager 必须重建实例，而不是把提交交给已关闭的 runtime
        CompletableFuture<Integer> result = entry.invoke();
        assertEquals("关闭后提交应落到重建的新实例并正常执行",
                7, result.get(20L, TimeUnit.SECONDS).intValue());

        ActorRuntime after = runtimes.get(ActorRuntimeProfile.GLOBAL);
        assertNotSame("映射里必须换成新实例", before, after);
        assertEquals("新实例应是可用状态", false, isShutdown(after));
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

    /**
     * 只做"提交并取回结果"的最小入口。
     */
    private static final class RebuildEntry extends ModuleActorEntry {
        private RebuildEntry() {
            super(MODULE, 2);
        }

        private CompletableFuture<Integer> invoke() {
            return invokeCritical(ActorKey.of(MODULE, "team", 1L), () -> 7);
        }
    }
}
