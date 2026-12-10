package com.zyd.game.gameserver.user;

import com.zyd.game.actor.ActorKey;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * <b>用户 Actor 的真实行为</b>：一个 userId 一个 actor —— 同一用户严格 FIFO，不同用户并行。
 *
 * <p><b>为什么这条必须走真 actor</b>：`UserSerialDispatchTest` 注入的是替身，只能证明「调用顺序对」；
 * 而「不同用户真的并行、同一用户真的串行」是<b>框架</b>给的保证。这里直接调
 * {@link UserActorRuntime#submit}，用闩锁观测执行顺序与并行度。
 *
 * <p><b>为什么断言「并行」而不是只断言「都跑了」</b>：用户的要求是「不要挤在一条通道上」。
 * 只断言「都跑了」在「全部串行」的实现下也会绿 —— 那条判据等于没测。
 *
 * <p><b>为什么不在这里关 actor runtime</b>：它是进程级、不可逆的（{@code ActorRuntimeControl} 的
 * 说明写着「关掉之后所有必须消费的排空都会被跳过」）。本类只提交、不关闭 ——
 * 关不关由进程退出决定，用例不该替整个 JVM 做这个决定。
 */
public class UserActorRuntimeTest {

    private static final long AWAIT_SECONDS = 10L;

    @Test
    public void shouldRunTheTaskOnTheUsersOwnActor() throws Exception {
        CountDownLatch ran = new CountDownLatch(1);
        AtomicBoolean accepted = new AtomicBoolean();

        accepted.set(UserActorRuntime.instance().submit(9_001L, ran::countDown));

        assertTrue("投递必须被接受（否则会静默回落到旧通道）", accepted.get());
        assertTrue("任务必须真的被执行", ran.await(AWAIT_SECONDS, TimeUnit.SECONDS));
    }

    @Test
    public void shouldKeepTasksOfTheSameUserInOrder() throws Exception {
        List<String> order = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch done = new CountDownLatch(3);

        for (int i = 0; i < 3; i++) {
            final int index = i;
            assertTrue(UserActorRuntime.instance().submit(9_002L, () -> {
                order.add("t" + index);
                done.countDown();
            }));
        }

        assertTrue("三个任务都该跑完", done.await(AWAIT_SECONDS, TimeUnit.SECONDS));
        assertEquals("同一用户的 actor 是 FIFO：顺序必须与提交顺序一致", List.of("t0", "t1", "t2"), order);
    }

    @Test
    public void shouldRunDifferentUsersInParallel() throws Exception {
        // 两个用户各自的任务互相等待：如果所有用户挤在同一条通道上，这里必然超时。
        CountDownLatch bothStarted = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean timedOut = new AtomicBoolean();

        for (long userId : new long[] {9_003L, 9_004L}) {
            assertTrue(UserActorRuntime.instance().submit(userId, () -> {
                bothStarted.countDown();
                try {
                    // 等对方也进来；超时说明「并行」不成立。
                    if (!release.await(AWAIT_SECONDS, TimeUnit.SECONDS)) {
                        timedOut.set(true);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }));
        }
        // 两个都进来之后才放行（谁先到都行）。
        boolean parallel = bothStarted.await(AWAIT_SECONDS, TimeUnit.SECONDS);
        release.countDown();

        assertTrue("不同用户必须能并行执行（挤在一条通道上会在这里超时）", parallel);
        assertTrue("任务内部不应观测到超时", !timedOut.get());
    }

    @Test
    public void keyShouldBeStableForTheSameUser() {
        // actor 的归属由 key 决定：同一个 userId 必须落到同一个 actor，否则「串行」就不成立。
        assertEquals("ms_user:user:9005", ActorKey.of(UserActorRuntime.MODULE, "user", 9_005L).encode());
    }
}
