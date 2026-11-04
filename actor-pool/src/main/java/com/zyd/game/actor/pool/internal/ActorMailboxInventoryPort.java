package com.zyd.game.actor.pool.internal;

/**
 * {@link ActorMailboxInventory} 需要 runtime 提供的三个"摘除收尾"动作。我把它抽成接口，
 * （见该类的"依赖方向"）。
 * <p>
 * <b>为什么是独立顶层接口而不是嵌套接口</b>：本接口是"邮箱清单与 runtime 之间的契约"，
 * 实现方（{@link ActorRuntime}）与使用方（清单、测试里的假实现）在<b>不同的文件</b>里，
 * 嵌套只会让 {@code ActorMailboxInventory.Port} 这种限定名散落到每一处 javadoc。
 * <p>
 * 这三件事都<b>只能由 runtime</b> 做（{@link #tryRemoveMailbox} 要索引，
 * {@link #dispatchActorDestroy} 要执行器，{@link #mustConsumeInFlight} 要计数），
 * 所以用回调而不是让清单自己去碰 runtime 的内部字段 —— 拆完之后
 * "谁拥有索引"仍然只有一个答案。
 */
public interface ActorMailboxInventoryPort {

    /**
     * 把邮箱从索引摘除。我要求"判定 + 摘除"与提交路径共用邮箱的提交锁。
     *
     * @param ignoreLifecyclePolicy true 表示"策略不参与"（模块卸载/强制摘除）
     * @return true 表示本次已成功摘除
     */
    boolean tryRemoveMailbox(ActorMailbox mailbox, long nowMillis, boolean ignoreLifecyclePolicy);

    /**
     * 摘除后异步回调 {@code onDestroy}。我要求独立线程、不持锁：回调可能阻塞。
     */
    void dispatchActorDestroy(ActorMailbox mailbox);

    /**
     * 当前正在执行的"必须消费"消息数量。我用它判断关闭时是否已排空。
     */
    long mustConsumeInFlight();
}
