package com.zyd.game.gameserver.module.room.runtime;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

import com.zyd.game.misc.room.runtime.RoomExecutor;

/**
 * <b>游戏服房间执行器</b>：把房间任务投到 {@link RoomActorRuntime} 的<b>房间 actor</b> 上串行执行。
 *
 * <p>「一个房间一个 actor」保证同房严格串行、不同房并行；拒绝（邮箱满 / runtime 关闭）
 * 与任务异常都兑现为 future 失败，不向调用方同步抛出。
 *
 * <p><b>同房间 Actor 上下文内联</b>：若当前线程已经在同一 {@code roomId} 的房间任务里，
 * 再向该房间投递会内联执行并返回已完成 future，避免「自己等自己」；
 * 不同 {@code roomId} 仍投到各自的房间 actor（不同房间互相独立，不能在一个房间的 actor 里
 * 直接执行另一个房间的状态修改）。
 *
 * <p><b>并发</b>：{@code currentRoomId} 只用于可变调用态标记，在 {@code finally} 中清理；
 * 底层 actor 提交接口线程安全。
 */
public final class RoomActorExecutor implements RoomExecutor {

    private final RoomActorRuntime actors;
    private final ThreadLocal<String> currentRoomId = new ThreadLocal<>();

    public RoomActorExecutor(RoomActorRuntime actors) {
        this.actors = Objects.requireNonNull(actors, "actors");
    }

    @Override
    public <T> CompletableFuture<T> execute(String roomId, Supplier<T> work) {
        if (roomId != null && roomId.equals(currentRoomId.get())) {
            try {
                return CompletableFuture.completedFuture(work.get());
            } catch (Throwable e) {
                return CompletableFuture.failedFuture(e);
            }
        }
        return actors.invoke(roomId, () -> {
            String previous = currentRoomId.get();
            currentRoomId.set(roomId);
            try {
                return work.get();
            } finally {
                if (previous == null) {
                    currentRoomId.remove();
                } else {
                    currentRoomId.set(previous);
                }
            }
        });
    }
}
