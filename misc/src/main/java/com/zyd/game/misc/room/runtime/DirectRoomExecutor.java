package com.zyd.game.misc.room.runtime;

import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/**
 * <b>单线程 / 测试用房间执行器</b>：在当前线程直接执行任务并返回已完成的 future。
 *
 * <p>任务抛出的任何异常都兑现为失败 future，不向调用方同步抛出 —— 与 Actor 执行器
 * 「调用方只看到 future」的语义保持一致，让 {@link RoomManager} 的调用方与用例不因执行器不同而分叉。
 *
 * <p><b>并发</b>：无状态，可共享。
 */
public final class DirectRoomExecutor implements RoomExecutor {

    /** 共享实例（无状态）。 */
    public static final DirectRoomExecutor INSTANCE = new DirectRoomExecutor();

    @Override
    public <T> CompletableFuture<T> execute(String roomId, Supplier<T> work) {
        try {
            return CompletableFuture.completedFuture(work.get());
        } catch (Throwable e) {
            return CompletableFuture.failedFuture(e);
        }
    }
}
