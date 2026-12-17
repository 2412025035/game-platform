package com.zyd.game.gameserver.zone;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Test;

import com.zyd.game.actor.ActorKey;
import com.zyd.game.risk.Feature;

/**
 * <b>服级功能 Actor 的真实行为</b>：同一 {@code (unitId, feature)} 严格串行，
 * 同一单元的不同 feature 真正并行。
 *
 * <h2>为什么必须走真 actor</h2>
 * 「不同 feature 互不阻塞」是<b>框架</b>给的保证（actor 身份由 key 决定），
 * 用替身只能证明「调用了 submit」，证明不了「没有挤在一条队列上」。
 *
 * <h2>为什么断言「并行」而不是只断言「都跑了」</h2>
 * 只断言「都跑了」在「全部串行」的实现下也会绿 —— 那条判据等于没测。
 * 这里让两个任务互相等待：串行时第一个会一直等第二个，必然超时。
 *
 * <h2>敏感性（1:1）</h2>
 * 把 {@link ZoneFeatureActorRuntime#keyOf} 改成忽略 feature（{@code ActorKey.of(MODULE, "zone", unitId)}）→
 * {@link #differentFeaturesOfTheSameUnitRunInParallel()} 红（超时）；
 * 同一单元的 {@code world_boss} 与 {@code rank} 会落到同一个 actor。
 *
 * <h2>为什么不在这里调 {@code close()}</h2>
 * 它关闭的是<b>整个 JVM</b> 里 {@code ms_zone_feature} 模块的 actor，且不可逆 ——
 * 用例不该替整个进程做这个决定（同 {@code UserActorRuntimeTest} 的取舍）。
 * 关闭语义由引擎关闭链覆盖。
 */
public class ZoneFeatureActorRuntimeTest {

    private static final long AWAIT_SECONDS = 10L;

    private static final int UNIT = 70;

    @Test
    public void sameUnitAndFeatureRunsStrictlySerially() throws Exception {
        int tasks = 100;
        CountDownLatch done = new CountDownLatch(tasks);
        AtomicInteger inFlight = new AtomicInteger();
        AtomicInteger peak = new AtomicInteger();

        for (int i = 0; i < tasks; i++) {
            assertTrue("投递必须被接受",
                    ZoneFeatureActorRuntime.instance().submit(UNIT, "world_boss", () -> {
                        int now = inFlight.incrementAndGet();
                        peak.accumulateAndGet(now, Math::max);
                        try {
                            Thread.sleep(1L);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        inFlight.decrementAndGet();
                        done.countDown();
                    }));
        }

        assertTrue("100 个任务都该跑完", done.await(AWAIT_SECONDS, TimeUnit.SECONDS));
        assertEquals("同一 (unitId, feature) 必须严格串行：峰值并发恒为 1", 1, peak.get());
        assertEquals("跑完后不应有残留", 0, inFlight.get());
    }

    @Test
    public void differentFeaturesOfTheSameUnitRunInParallel() throws Exception {
        CountDownLatch bothStarted = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean timedOut = new AtomicBoolean();

        for (String feature : new String[]{"world_boss", "rank"}) {
            assertTrue(ZoneFeatureActorRuntime.instance().submit(UNIT, feature, () -> {
                bothStarted.countDown();
                try {
                    if (!release.await(AWAIT_SECONDS, TimeUnit.SECONDS)) {
                        timedOut.set(true);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }));
        }
        boolean parallel = bothStarted.await(AWAIT_SECONDS, TimeUnit.SECONDS);
        release.countDown();

        assertTrue("同一单元的不同 feature 必须能并行（挤在一条队列上会在这里超时）", parallel);
        assertFalse("任务内部不应观测到超时", timedOut.get());
    }

    @Test
    public void differentUnitsRunInParallel() throws Exception {
        CountDownLatch bothStarted = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);

        for (int unitId : new int[]{70, 71}) {
            assertTrue(ZoneFeatureActorRuntime.instance().submit(unitId, "world_boss", () -> {
                bothStarted.countDown();
                try {
                    release.await(AWAIT_SECONDS, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }));
        }
        boolean parallel = bothStarted.await(AWAIT_SECONDS, TimeUnit.SECONDS);
        release.countDown();

        assertTrue("不同单元必须能并行（合服/跨服时两个单元的 Boss 互不阻塞）", parallel);
    }

    @Test
    public void actorKeySeparatesUnitAndFeature() {
        ActorKey worldBoss = ZoneFeatureActorRuntime.keyOf(UNIT, "world_boss");
        ActorKey rank = ZoneFeatureActorRuntime.keyOf(UNIT, "rank");
        ActorKey otherUnit = ZoneFeatureActorRuntime.keyOf(71, "world_boss");

        assertEquals("zone_feature:world_boss:70", worldBoss.encode());
        assertNotEquals("同单元不同 feature 必须是不同 actor", worldBoss.encode(), rank.encode());
        assertNotEquals("同 feature 不同单元必须是不同 actor", worldBoss.encode(), otherUnit.encode());
        assertEquals(UNIT, worldBoss.id());
        assertEquals("world_boss", worldBoss.variant());
        assertEquals(ZoneFeatureActorRuntime.MODULE, worldBoss.actorType());
    }

    @Test
    public void nonPositiveUnitIdIsRejected() {
        for (int unitId : new int[]{0, -1}) {
            try {
                ZoneFeatureActorRuntime.instance().submit(unitId, "world_boss", () -> {
                });
                fail("unitId <= 0 必须抛（不能返回 false 被当成「忙」重试）：" + unitId);
            } catch (IllegalArgumentException expected) {
                assertTrue("消息要带 unitId：" + expected.getMessage(),
                        expected.getMessage().contains(String.valueOf(unitId)));
            }
        }
    }

    @Test
    public void blankFeatureIsRejected() {
        for (String feature : new String[]{null, "", "   "}) {
            try {
                ZoneFeatureActorRuntime.instance().submit(UNIT, feature, () -> {
                });
                fail("空白 feature 必须抛：空 feature 等于把全服塞进一条队列");
            } catch (IllegalArgumentException expected) {
                assertTrue("消息要点明 feature：" + expected.getMessage(),
                        expected.getMessage().contains("feature"));
            }
        }
    }

    @Test
    public void featureWithSeparatorIsRejected() {
        try {
            ZoneFeatureActorRuntime.instance().submit(UNIT, "world:boss", () -> {
            });
            fail("feature 含 ':' 必须抛：它会把 actor key 切成另一组段");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("world:boss"));
        }
    }

    @Test
    public void nullTaskIsRejected() {
        try {
            ZoneFeatureActorRuntime.instance().submit(UNIT, "world_boss", null);
            fail("task 为 null 必须抛");
        } catch (NullPointerException expected) {
            assertTrue(expected.getMessage().contains("task"));
        }
    }

    @Test
    public void submitAndSubmitCriticalBothDeliver() throws Exception {
        CountDownLatch delivered = new CountDownLatch(2);
        assertTrue(ZoneFeatureActorRuntime.instance().submit(UNIT, "auction", delivered::countDown));
        assertTrue(ZoneFeatureActorRuntime.instance().submit(UNIT, "auction", delivered::countDown));
        assertTrue("两个级别都必须真的被执行", delivered.await(AWAIT_SECONDS, TimeUnit.SECONDS));
    }
}
