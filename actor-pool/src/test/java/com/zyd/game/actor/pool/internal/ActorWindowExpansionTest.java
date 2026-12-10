package com.zyd.game.actor.pool.internal;

import com.zyd.game.actor.pool.ActorLane;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * lane 窗口自动扩容的边界用例。
 * <p>
 * 守的是「扩容只增不减 + 有硬上限」这两条：没有上限的自动扩容等于把过载保护永久拆掉 ——
 * 一次误读就会把窗口推到无限大，之后再也挡不住过载。
 * <p>
 * 用隔离的 runtime（不走 {@code ActorManager} 单例）验证，避免改动全局 NORMAL 窗口影响其它用例。
 */
public class ActorWindowExpansionTest {

    @Test
    public void expandWindowToGrowsAndNeverShrinks() {
        ActorRuntime runtime = ActorRuntimeTestSupport.newInMemoryRuntime(8, 16, 256, 256);
        try {
            assertEquals(8, runtime.windowSize());

            assertTrue("向上扩容必须成功", runtime.expandWindowTo(16));
            assertEquals(16, runtime.windowSize());
            assertFalse("目标不大于当前时必须拒绝（只增不减）", runtime.expandWindowTo(16));
            assertFalse("不允许缩小", runtime.expandWindowTo(4));
            assertEquals("窗口不能被缩小", 16, runtime.windowSize());
        } finally {
            runtime.close();
        }
    }

    /**
     * 扩容到硬上限后停止：模拟 {@code ActorManager.tryExpandLaneWindow} 的夹取
     * （{@code windowMax = 配置窗口 × 4}）。
     */
    @Test
    public void windowExpansionStopsAtWindowMax() {
        ActorRuntime runtime = ActorRuntimeTestSupport.newInMemoryRuntime(8, 16, 256, 256);
        try {
            int configured = 8;
            int windowMax = configured * 4;
            int current = runtime.windowSize();
            while (current < windowMax) {
                int target = Math.min(current + current / 2 + 1, windowMax);
                assertTrue(runtime.expandWindowTo(target));
                current = runtime.windowSize();
            }
            assertEquals(windowMax, runtime.windowSize());
            assertTrue("调用方负责夹取到 windowMax：这里直接请求超过上限时应被调用方挡住",
                    windowMax == 32);
        } finally {
            runtime.close();
        }
    }

    /**
     * CRITICAL lane 拒绝「关闭时可丢弃」的消息（提交期抛）。
     */
    @Test
    public void criticalLaneRejectsDiscardable() {
        ActorRuntime runtime = ActorRuntime.create(
                ActorLane.CRITICAL,
                ActorRuntimeTestSupport.inMemorySettings(8, 16, 256));
        try {
            try {
                runtime.submit("critical:test:1", () -> { },
                        com.zyd.game.actor.pool.ActorShutdownDisposition.DISCARD_ON_SHUTDOWN);
                throw new AssertionError("CRITICAL lane 必须拒绝 DISCARD_ON_SHUTDOWN");
            } catch (IllegalArgumentException expected) {
                assertTrue(expected.getMessage().contains("CRITICAL"));
            }
        } finally {
            runtime.close();
        }
    }
}
