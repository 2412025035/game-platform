package com.zyd.game.crossserver;

import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.junit.Test;

import com.zyd.game.actor.ActorKey;

/** CrossActorDispatcher 的有界同步等待：Actor 忙时不无限 join。 */
public class CrossActorDispatcherTest {

    @Test
    public void callWithTimeoutFailsWithTimeoutInsteadOfWaitingForever() throws Exception {
        CrossActorDispatcher dispatcher = new CrossActorDispatcher("actor_timeout_test_" + System.nanoTime());
        ActorKey key = dispatcher.shardActor(0);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        dispatcher.invokeAsync(key, () -> {
            entered.countDown();
            try {
                release.await(2, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return null;
        });
        assertTrue(entered.await(2, TimeUnit.SECONDS));
        long startNanos = System.nanoTime();
        try {
            CompletionException error = assertThrows(CompletionException.class,
                    () -> dispatcher.call(key, () -> "next", 80));
            assertTrue("超时应是 TimeoutException: " + error.getCause(), error.getCause() instanceof TimeoutException);
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            assertTrue("有界等待应在超时附近返回: " + elapsedMs + "ms", elapsedMs < 1_000L);
        } finally {
            release.countDown();
        }
    }
}
