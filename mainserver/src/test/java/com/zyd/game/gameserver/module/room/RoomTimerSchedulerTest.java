package com.zyd.game.gameserver.module.room;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.Test;

/**
 * {@link RoomTimerScheduler}：到期任务必须<b>回投房间上下文</b>，而不是在调度线程上直接执行。
 *
 * <p>用可编排的 {@link RoomTimerScheduler.Registrar} 代替真实调度器：
 * 断言的是「注册了什么、取消有没有生效、投到哪里」，不依赖线程与时钟。
 */
public class RoomTimerSchedulerTest {

    /** 手动触发的一次性任务登记表。 */
    static final class ManualRegistrar implements RoomTimerScheduler.Registrar {
        final List<Runnable> tasks = new ArrayList<>();
        final List<Long> delays = new ArrayList<>();
        final List<AtomicBoolean> cancelled = new ArrayList<>();

        @Override
        public Future<?> register(Runnable task, long delayMillis) {
            tasks.add(task);
            delays.add(delayMillis);
            AtomicBoolean flag = new AtomicBoolean();
            cancelled.add(flag);
            return new Future<>() {
                @Override
                public boolean cancel(boolean mayInterruptIfRunning) {
                    return flag.compareAndSet(false, true);
                }

                @Override
                public boolean isCancelled() {
                    return flag.get();
                }

                @Override
                public boolean isDone() {
                    return flag.get();
                }

                @Override
                public Object get() {
                    throw new UnsupportedOperationException();
                }

                @Override
                public Object get(long timeout, java.util.concurrent.TimeUnit unit) {
                    throw new UnsupportedOperationException();
                }
            };
        }

        void fire(int index) {
            if (!cancelled.get(index).get()) {
                tasks.get(index).run();
            }
        }
    }

    private final ManualRegistrar registrar = new ManualRegistrar();
    private final List<String> dispatched = new ArrayList<>();

    private RoomTimerScheduler scheduler() {
        return new RoomTimerScheduler("room-1", (roomId, task) -> {
            dispatched.add(roomId);
            task.run();
        }, registrar);
    }

    @Test
    public void firedTaskIsDispatchedToRoomContext() {
        RoomTimerScheduler scheduler = scheduler();
        AtomicBoolean ran = new AtomicBoolean();
        scheduler.scheduleOnce(1_000L, () -> ran.set(true));

        assertEquals(List.of(1_000L), registrar.delays);
        assertFalse("注册时不能立刻执行", ran.get());

        registrar.fire(0);

        assertTrue(ran.get());
        assertEquals("到期任务必须投回房间上下文（actor），不能在调度线程直接跑", List.of("room-1"), dispatched);
    }

    @Test
    public void cancelPreventsDispatch() {
        RoomTimerScheduler scheduler = scheduler();
        AtomicBoolean ran = new AtomicBoolean();
        TimerSchedulerHandle handle = new TimerSchedulerHandle(scheduler.scheduleOnce(500L, () -> ran.set(true)));

        handle.cancel();
        registrar.fire(0);

        assertFalse(ran.get());
        assertTrue(dispatched.isEmpty());
    }

    @Test
    public void negativeDelayIsClampedToZero() {
        scheduler().scheduleOnce(-5L, () -> {
        });
        assertEquals(List.of(0L), registrar.delays);
    }

    /** 简单的包装，避免用例里重复写两行 cancel。 */
    private record TimerSchedulerHandle(com.zyd.game.misc.room.core.TimerScheduler.TimerHandle delegate) {
        void cancel() {
            delegate.cancel();
        }
    }
}
