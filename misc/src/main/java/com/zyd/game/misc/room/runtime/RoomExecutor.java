package com.zyd.game.misc.room.runtime;

import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/**
 * <b>按 roomId 串行执行房间任务</b>：房间核心与运行时之间的唯一执行边界。
 *
 * <h2>为什么返回 {@link CompletableFuture}</h2>
 * 拒绝（邮箱满 / 运行时关闭）、任务内异常、取消都统一落到 future 的失败完成；
 * {@link RoomManager} 不再自己 {@code new CompletableFuture} 手工 {@code complete}。
 * 未来远程实现（房间在别的进程）天然返回 future。
 *
 * <h2>实现约束</h2>
 * <ul>
 *   <li>同一 {@code roomId} 的任务严格串行；</li>
 *   <li>返回值在任务实际执行完成后完成；任务抛出的异常兑现到 future；</li>
 *   <li>若当前线程已在同一 Actor 的串行上下文里，实现必须<b>内联执行</b>并返回已完成 future，
 *       避免「自己等自己」的死锁；</li>
 *   <li>实现不得在 Actor 消息体内阻塞等待其它 Actor。</li>
 * </ul>
 *
 * <p><b>并发</b>：实现必须线程安全，可从任意线程调用。
 */
@FunctionalInterface
public interface RoomExecutor {

    /**
     * 在指定房间的串行上下文执行 {@code work}。
     *
     * @param roomId 房号
     * @param work   房间任务
     * @param <T>    结果类型
     * @return 完成信号；拒绝 / 异常时失败完成，不悬挂
     */
    <T> CompletableFuture<T> execute(String roomId, Supplier<T> work);
}
