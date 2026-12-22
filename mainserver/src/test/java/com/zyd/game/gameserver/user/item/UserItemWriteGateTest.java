package com.zyd.game.gameserver.user.item;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Test;

import com.zyd.game.gameserver.constant.ResultConst;
import com.zyd.game.gameserver.zone.placement.PlacementDecision;

/**
 * 写闸门的三条路：在线投给 Actor 并等结果、投不出去落到锁、超时/中断报「未知」。
 *
 * <p><b>为什么每条都要有用例</b>：这三条路的失败方式互不相同，而且都只在并发下暴露 ——
 * 说错一条的后果不是「慢」，而是「多发」或「漏发」：
 * <ul>
 *   <li>在线却直跑 → 与 Actor 里的写入并发，余额互相覆盖；</li>
 *   <li>投不出去却静默丢 → 调用方以为发了，其实没发；</li>
 *   <li>超时却报「失败」 → 调用方换新 id 重发，而工作可能已经执行完。</li>
 * </ul>
 *
 * <p><b>JUnit 4.12</b>：本模块没有 {@code assertThrows}，期望异常用「try + fail」写法。
 */
public class UserItemWriteGateTest {

    private static final long USER_ID = 9527L;

    /** 记录投递；可配置「拒绝」与「直接执行」。 */
    private static final class FakeDispatcher implements UserItemWriteGate.SerialDispatcher {

        private final List<Long> userIds = new ArrayList<>();

        private final List<Runnable> works = new ArrayList<>();

        private boolean accept = true;

        private boolean runInline;

        @Override
        public ResultConst post(long userId, Runnable work) {
            userIds.add(userId);
            if (!accept) {
                return ResultConst.EXCEPTION;
            }
            if (runInline) {
                work.run();
            } else {
                works.add(work);
            }
            return ResultConst.SUCCESS;
        }

        void runAll() {
            works.forEach(Runnable::run);
        }
    }

    /** 在「投递」里同步执行工作（模拟 Actor 立刻跑完）。 */
    private static UserItemWriteGate gateOnline(FakeDispatcher dispatcher) {
        dispatcher.runInline = true;
        return new UserItemWriteGate(userId -> true, dispatcher, 500L);
    }

    private static UserItemWriteGate gateOffline(FakeDispatcher dispatcher) {
        return new UserItemWriteGate(userId -> false, dispatcher, 500L);
    }

    @Test
    public void drainBarrierWaitsForInFlightWriteAndBlocksNewWrites() throws Exception {
        FakeDispatcher dispatcher = new FakeDispatcher();
        UserItemWriteGate gate = gateOffline(dispatcher);
        CountDownLatch writeEntered = new CountDownLatch(1);
        CountDownLatch releaseWrite = new CountDownLatch(1);
        List<String> sequence = new java.util.concurrent.CopyOnWriteArrayList<>();
        ExecutorService pool = Executors.newFixedThreadPool(3);
        try {
            java.util.concurrent.Future<String> inFlight = pool.submit(() -> gate.call(USER_ID, () -> {
                sequence.add("write-start");
                writeEntered.countDown();
                try {
                    assertTrue(releaseWrite.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
                sequence.add("write-end");
                return "done";
            }));
            assertTrue(writeEntered.await(5, TimeUnit.SECONDS));

            java.util.concurrent.Future<?> drain = pool.submit(() ->
                    UserItemWriteGate.runInDrainBarrier(() -> sequence.add("flush")));
            Thread.sleep(100);
            assertFalse("在途写未结束时刷库屏障不能进入", sequence.contains("flush"));

            java.util.concurrent.Future<String> nextWrite = pool.submit(() -> gate.call(USER_ID, () -> {
                sequence.add("next-write");
                return "next";
            }));
            Thread.sleep(100);
            assertFalse("屏障持有期间新写不能插入", sequence.contains("next-write"));

            releaseWrite.countDown();
            assertEquals("done", inFlight.get(5, TimeUnit.SECONDS));
            drain.get(5, TimeUnit.SECONDS);
            assertEquals("next", nextWrite.get(5, TimeUnit.SECONDS));
            assertEquals("铁律：在途写结束 → 刷库屏障 → 后续写",
                    List.of("write-start", "write-end", "flush", "next-write"), sequence);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    public void onlineGoesToTheActorAndReturnsItsResult() {
        FakeDispatcher dispatcher = new FakeDispatcher();
        UserItemWriteGate gate = gateOnline(dispatcher);

        String value = gate.call(USER_ID, () -> "done");

        assertEquals("done", value);
        assertEquals("必须投到该用户自己的 actor（按 userId）", List.of(USER_ID), dispatcher.userIds);
    }

    @Test
    public void offlineRunsInlineUnderTheLock() {
        FakeDispatcher dispatcher = new FakeDispatcher();
        UserItemWriteGate gate = gateOffline(dispatcher);
        AtomicInteger runs = new AtomicInteger();

        String value = gate.call(USER_ID, () -> {
            runs.incrementAndGet();
            return "inline";
        });

        assertEquals("inline", value);
        assertEquals(1, runs.get());
        assertTrue("离线用户没有 Actor 可投：不能凭空建一个", dispatcher.userIds.isEmpty());
    }

    @Test
    public void refusedDispatchWhileStillOnlineIsReportedAsBusy() {
        // 在线但 Actor 收不下（邮箱满 / 正在关闭）：不能就地执行 —— 该用户可能还有排在
        // Actor 里的写，就地执行会与它并发。必须报「忙」，让调用方按原身份重试。
        FakeDispatcher dispatcher = new FakeDispatcher();
        dispatcher.accept = false;
        UserItemWriteGate gate = new UserItemWriteGate(userId -> true, dispatcher, 500L);
        AtomicInteger runs = new AtomicInteger();

        try {
            gate.call(USER_ID, runs::incrementAndGet);
            fail("在线却投不出去时必须报忙，不能就地执行");
        } catch (ItemWriteUnknownException e) {
            assertTrue("消息要说清是「收不下」而不是「状态反复变化」，实际：" + e.getMessage(),
                    e.getMessage().contains("收不下"));
        }
        assertEquals("绝不能就地执行", 0, runs.get());
        assertEquals("必须先把 actor 试一次", List.of(USER_ID), dispatcher.userIds);
    }

    @Test
    public void wentOfflineAfterTheDispatchWasRefusedRunsInline() {
        // 在线检查通过、投递时刚好掉线（会话已结束）：这时就地执行是安全的。
        FakeDispatcher dispatcher = new FakeDispatcher();
        dispatcher.accept = false;
        AtomicInteger checks = new AtomicInteger();
        // 第 1 次（投递前）在线；之后都离线。
        UserItemWriteGate gate = new UserItemWriteGate(userId -> checks.incrementAndGet() == 1,
                dispatcher, 500L);

        String value = gate.call(USER_ID, () -> "inline");

        assertEquals("inline", value);
        assertEquals("试过一次 actor 之后才走锁路径", List.of(USER_ID), dispatcher.userIds);
    }

    @Test
    public void timeoutIsUnknownNotFailure() {
        FakeDispatcher dispatcher = new FakeDispatcher();
        // 投出去但不执行：模拟「Actor 还在排队」。
        UserItemWriteGate gate = new UserItemWriteGate(userId -> true, dispatcher, 50L);

        try {
            gate.call(USER_ID, () -> "never");
            fail("等不到结果时必须抛「未知」，不能当成「没执行」");
        } catch (ItemWriteUnknownException e) {
            assertTrue("消息要告诉人怎么处置，实际：" + e.getMessage(),
                    e.getMessage().contains("按原 commandId 重查"));
        }
    }

    @Test
    public void migratingOwnershipRejectsBeforeDispatch() {
        FakeDispatcher dispatcher = new FakeDispatcher();
        AtomicInteger runs = new AtomicInteger();
        UserItemWriteGate gate = new UserItemWriteGate(userId -> true, dispatcher, 500L,
                userId -> PlacementDecision.MIGRATING);

        try {
            gate.call(USER_ID, runs::incrementAndGet);
            fail("排空中必须拒绝新写");
        } catch (ItemWriteRejectedException e) {
            assertEquals(ItemWriteRejectedException.REASON_MIGRATING, e.reason());
            assertTrue("消息要说明可以等切主后重试：" + e.getMessage(),
                    e.getMessage().contains("等切主完成后"));
        }
        assertEquals("拒绝发生在投递之前，绝不能执行", 0, runs.get());
        assertTrue("拒绝发生在投递之前", dispatcher.userIds.isEmpty());
    }

    @Test
    public void notOwnerRejectsBeforeDispatch() {
        FakeDispatcher dispatcher = new FakeDispatcher();
        AtomicInteger runs = new AtomicInteger();
        UserItemWriteGate gate = new UserItemWriteGate(userId -> true, dispatcher, 500L,
                userId -> PlacementDecision.NOT_OWNER);

        try {
            gate.call(USER_ID, runs::incrementAndGet);
            fail("已失权/归属在别的节点时必须拒绝");
        } catch (ItemWriteRejectedException e) {
            assertEquals(ItemWriteRejectedException.REASON_NOT_OWNER, e.reason());
            assertTrue("消息要说明不要重试原命令：" + e.getMessage(),
                    e.getMessage().contains("不要重试原命令"));
        }
        assertEquals("拒绝发生在投递之前，绝不能执行", 0, runs.get());
        assertTrue("拒绝发生在投递之前", dispatcher.userIds.isEmpty());
    }

    @Test
    public void unknownOwnershipKeepsTheOldBehaviour() {
        FakeDispatcher dispatcher = new FakeDispatcher();
        UserItemWriteGate gate = new UserItemWriteGate(userId -> false, dispatcher, 500L,
                userId -> PlacementDecision.UNKNOWN);

        assertEquals("没有归属记录（P0 静态口径）必须放行：接入前怎么写现在还怎么写",
                "inline", gate.call(USER_ID, () -> "inline"));
    }

    @Test
    public void exceptionInsideTheActorIsRethrownAsIs() {        FakeDispatcher dispatcher = new FakeDispatcher();
        UserItemWriteGate gate = gateOnline(dispatcher);

        try {
            gate.call(USER_ID, () -> {
                throw new ItemCommandConflictException("cmd-1", "同键不同载荷");
            });
            fail("动作里的异常要原样回到调用线程");
        } catch (ItemCommandConflictException e) {
            assertEquals("cmd-1", e.commandId());
        }
    }

    @Test
    public void sameUserIsSerializedOnTheOfflinePath() throws Exception {
        UserItemWriteGate gate = gateOffline(new FakeDispatcher());
        AtomicInteger inside = new AtomicInteger();
        AtomicBoolean overlap = new AtomicBoolean();
        CountDownLatch start = new CountDownLatch(1);
        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<java.util.concurrent.Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    gate.call(USER_ID, () -> {
                        if (inside.incrementAndGet() > 1) {
                            overlap.set(true);
                        }
                        try {
                            Thread.sleep(5L);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        inside.decrementAndGet();
                        return null;
                    });
                    return null;
                }));
            }
            start.countDown();
            for (java.util.concurrent.Future<?> future : futures) {
                future.get(10, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        assertFalse("同一用户的离线写不能被两个线程同时执行", overlap.get());
    }

    @Test
    public void goingOnlineWhileWaitingForTheLockRetriesThroughTheActor() {
        // 第一次检查说离线 → 拿锁时又说在线 → 必须回到 Actor，而不是在持锁状态下投递并等待
        // （工作若也走这道闸门，就会自己等自己）。
        FakeDispatcher dispatcher = new FakeDispatcher();
        dispatcher.runInline = true;
        AtomicInteger checks = new AtomicInteger();
        UserItemWriteGate gate = new UserItemWriteGate(
                userId -> checks.incrementAndGet() > 1, dispatcher, 500L);

        String value = gate.call(USER_ID, () -> "from-actor");

        assertEquals("from-actor", value);
        assertEquals("在线状态变化后必须改走 actor", List.of(USER_ID), dispatcher.userIds);
    }

    @Test
    public void flappingOnlineStateIsReportedAsUnknown() {
        // 脚本化的在线状态：投递前在线、投递后离线、拿锁时又在线 —— 反复 3 次必须报未知，不能死循环。
        boolean[] script = {true, false, true, true, false, true, true, false, true};
        AtomicInteger index = new AtomicInteger();
        FakeDispatcher dispatcher = new FakeDispatcher();
        dispatcher.accept = false;
        UserItemWriteGate gate = new UserItemWriteGate(
                userId -> script[Math.min(index.getAndIncrement(), script.length - 1)], dispatcher, 100L);

        try {
            gate.call(USER_ID, () -> "never");
            fail("在线状态反复变化时必须报未知");
        } catch (ItemWriteUnknownException e) {
            assertTrue("应当报「反复变化」，实际：" + e.getMessage(), e.getMessage().contains("反复变化"));
        }
    }

    @Test
    public void rejectsNonPositiveUserId() {
        try {
            gateOffline(new FakeDispatcher()).call(0L, () -> null);
            fail("userId<=0 不该走到任何一条路");
        } catch (IllegalArgumentException expected) {
            assertTrue(true);
        }
    }
}
