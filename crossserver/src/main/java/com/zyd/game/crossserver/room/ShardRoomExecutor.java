package com.zyd.game.crossserver.room;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

import com.zyd.game.actor.ActorKey;
import com.zyd.game.crossserver.CrossActorDispatcher;
import com.zyd.game.misc.room.runtime.RoomExecutor;

/**
 * <b>跨服房间执行器</b>：把房间任务投到 {@link CrossActorDispatcher} 的组级分片 Actor 上执行。
 *
 * <ul>
 *   <li>当前线程已在该分片 Actor 的串行上下文里（{@link #callInActor}/{@link #runInActor} 包住的
 *       RPC 处理器或计时器回调）：<b>内联执行</b>并返回已完成的 future，避免「自己等自己」；</li>
 *   <li>其它线程：经 {@link CrossActorDispatcher#invokeAsync} 投递，返回 future（不阻塞调用线程）。</li>
 * </ul>
 *
 * <p><b>并发</b>：{@code inActor} 是线程本地标记（仅用于可变调用态），无论成功或异常都在
 * {@code finally} 中恢复；{@link CrossActorDispatcher} 线程安全。
 */
public final class ShardRoomExecutor implements RoomExecutor {

    private final CrossActorDispatcher dispatcher;
    private final int groupIndex;
    private final ThreadLocal<Boolean> inActor = new ThreadLocal<>();

    /**
     * @param dispatcher 跨服业务 Actor 入口
     * @param groupIndex 本单元所在分片组（组级 Actor 的分片号）
     */
    public ShardRoomExecutor(CrossActorDispatcher dispatcher, int groupIndex) {
        this.dispatcher = Objects.requireNonNull(dispatcher, "dispatcher");
        this.groupIndex = groupIndex;
    }

    /** 组级 Actor 的 key。 */
    public ActorKey shardActor() {
        return dispatcher.shardActor(groupIndex);
    }

    /** 在当前线程标记「处于分片 Actor 串行上下文」并执行（嵌套调用可重入）。 */
    public <T> T callInActor(Supplier<T> body) {
        Objects.requireNonNull(body, "body");
        Boolean previous = inActor.get();
        inActor.set(Boolean.TRUE);
        try {
            return body.get();
        } finally {
            if (previous == null) {
                inActor.remove();
            } else {
                inActor.set(previous);
            }
        }
    }

    /** 同 {@link #callInActor}，无返回值版本。 */
    public void runInActor(Runnable body) {
        Objects.requireNonNull(body, "body");
        callInActor(() -> {
            body.run();
            return null;
        });
    }

    /** 当前线程是否正处于本执行器的 Actor 串行上下文。 */
    public boolean isInActorContext() {
        return Boolean.TRUE.equals(inActor.get());
    }

    @Override
    public <T> CompletableFuture<T> execute(String roomId, Supplier<T> work) {
        Objects.requireNonNull(roomId, "roomId");
        Objects.requireNonNull(work, "work");
        if (isInActorContext()) {
            try {
                return CompletableFuture.completedFuture(work.get());
            } catch (Throwable e) {
                return CompletableFuture.failedFuture(e);
            }
        }
        return dispatcher.invokeAsync(shardActor(), () -> callInActor(work));
    }
}
