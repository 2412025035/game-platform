package com.zyd.game.actor.pool.internal;

/**
 * {@link ActorRuntimeMailboxRecycler} 需要 runtime 提供的四件事。我把它抽成接口，回收器就不必认识整个运行时。
 * <p>
 * <b>为什么是独立顶层接口而不是嵌套接口</b>：本接口是"回收器与 runtime 之间的契约"，
 * 实现方（{@link ActorRuntime}）与使用方（回收器、测试里的假实现）在<b>不同的文件</b>里，
 * 嵌套只会让 {@code ActorRuntimeMailboxRecycler.Port} 这种限定名出现在每一处 javadoc 与测试中。
 * <p>
 * <b>并发约定</b>：本接口的方法会在<b>控制面扫描线程</b>上被调用
 * （{@link #isActive()} / {@link #permitUsagePercent()} / {@link #readyQueueUsagePercent()} 是纯读，
 * {@link #tryRemoveMailbox} 内部要过邮箱自己的提交锁）。实现方<b>不得</b>在这里做业务 IO
 * 或阻塞等待 —— 控制面定时池只有 2 个线程，服务所有 runtime。
 */
public interface ActorRuntimeMailboxRecyclerPort {

    /**
     * runtime 是否仍处于可运行状态。我让回收器关闭后不再扫描。
     */
    boolean isActive();

    /**
     * 最终摘除。我要求"判定 + 摘除 + 标记 retired"在邮箱提交锁内一起完成。
     *
     * @return true 表示本次已成功摘除
     */
    boolean tryRemoveMailbox(ActorMailbox mailbox, long nowMillis);

    /**
     * 并发许可使用率（0-100）。我把它作为压力触发的输入之一。
     */
    int permitUsagePercent();

    /**
     * ready 队列占用率（0-100）。我把它作为压力触发的另一个输入。
     */
    int readyQueueUsagePercent();
}
