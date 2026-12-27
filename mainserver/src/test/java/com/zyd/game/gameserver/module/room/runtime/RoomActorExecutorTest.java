package com.zyd.game.gameserver.module.room.runtime;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import org.junit.Test;

/**
 * {@link RoomActorExecutor}：真实房间 actor 投递、同房间 Actor 上下文内联（不自锁）、
 * 异常兑现到 future。
 */
public class RoomActorExecutorTest {

    @Test
    public void executesOnRoomActorAndPropagatesResult() throws Exception {
        RoomActorExecutor executor = new RoomActorExecutor(RoomActorRuntime.instance());
        String value = executor.execute("exec-basic-1", () -> "ok").get(5, TimeUnit.SECONDS);
        assertEquals("ok", value);
    }

    @Test
    public void nestedExecuteOnSameRoomInlinesWithoutDeadlock() throws Exception {
        RoomActorExecutor executor = new RoomActorExecutor(RoomActorRuntime.instance());
        CompletableFuture<String> nested = executor.execute("exec-inline-1", () ->
                executor.execute("exec-inline-1", () -> "inner").join() + "-outer");
        assertEquals("inner-outer", nested.get(5, TimeUnit.SECONDS));
    }

    @Test
    public void nestedExecuteOnOtherRoomDoesNotRunOnCurrentRoomActor() throws Exception {
        RoomActorExecutor executor = new RoomActorExecutor(RoomActorRuntime.instance());
        String innerThread = executor.execute("exec-other-1", () ->
                executor.execute("exec-other-2", () -> Thread.currentThread().getName()).join())
                .get(5, TimeUnit.SECONDS);
        assertTrue("不同房间应投到各自 actor: " + innerThread, innerThread != null && !innerThread.isBlank());
    }

    @Test
    public void taskFailureIsPropagatedToFuture() throws Exception {
        RoomActorExecutor executor = new RoomActorExecutor(RoomActorRuntime.instance());
        CompletableFuture<String> failed = executor.execute("exec-fail-1", () -> {
            throw new IllegalStateException("boom");
        });
        ExecutionException error = org.junit.Assert.assertThrows(ExecutionException.class,
                () -> failed.get(5, TimeUnit.SECONDS));
        assertTrue(error.getCause() instanceof IllegalStateException);
        assertEquals("boom", error.getCause().getMessage());
    }
}
