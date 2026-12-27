package com.zyd.game.crossserver.match;

import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

import com.zyd.game.crossserver.CrossActorDispatcher;
import com.zyd.game.misc.room.runtime.RoomExecutor;

/**
 * 测试用「真实分片 Actor」执行器：把房间任务投到 {@link CrossActorDispatcher} 的组级 Actor 上执行，
 * 而不是在调用线程里直接跑。
 *
 * <p><b>为什么单测也要起 actor 运行时</b>：同步执行器会把「在 Actor 线程里再投同一 Actor」的自锁、
 * 邮箱串行与跨线程可见性全部掩盖（真进程下 {@code room.enter} 曾因此卡到 RPC 超时）。
 * 用真 Actor 跑，测试断言的行为才与生产一致。
 */
final class TestActorExecutors {

    /** 测试专用 purpose：与生产 purpose 隔离，同一 JVM 内所有测试共享这条 Actor 队列。 */
    private static final CrossActorDispatcher DISPATCHER = new CrossActorDispatcher("test_room_actor_runtime");

    private TestActorExecutors() {
    }

    static CrossActorDispatcher dispatcher() {
        return DISPATCHER;
    }

    static RoomExecutor actorBacked() {
        return new RoomExecutor() {
            @Override
            public <T> CompletableFuture<T> execute(String roomId, Supplier<T> work) {
                return DISPATCHER.invokeAsync(DISPATCHER.shardActor(0), work);
            }
        };
    }
}
