package com.zyd.game.actor.pool;

/**
 * 单个 runtime 档位的运行态快照（<b>只读观测出口</b>）。我把内部字段拷成不可变记录，调用方拿不到内部引用。
 * <p>
 * 为什么需要：此前这些数据（邮箱数、队列深度、拒绝次数、passivation 失败次数）只存在于内部字段里，
 * 线上无法回答"背压是否发生、回收是否生效、执行器是否不可用"这类问题，排障只能翻日志。
 * <p>
 * 采集方式：{@link ActorRuntimeMonitor#snapshot()}（由监控任务定时调用），
 * 本记录是纯数据，不持有任何内部引用（不会造成状态逃逸）。
 *
 * @param lane                 执行资源池（CRITICAL / NORMAL / BEST_EFFORT）
 * @param mailboxCount         当前邮箱数（≈ 活跃 actor 数）
 * @param readyQueueDepth      中央 ready 队列深度（待调度邮箱数）
 * @param overflowQueueDepth   溢出队列深度（ready 队列满时的暂存，正常应接近 0）
 * @param runningSlices        正在执行的消息时间片数（≤ 并发窗口）
 * @param rejectedSubmissions  因邮箱满被拒绝的提交数（背压计数器，累计）
 * @param scheduleFailures     提交 mailbox 给执行器失败的次数（执行器不可用，累计）
 * @param passivationFailures  passivation 失败次数（落库等失败，累计）
 * @param recycle              回收面的读数（见 {@link ActorRecycleStats}，只有合起来读才有意义）
 * @param shutdown             runtime 是否已关闭
 */
public record ActorRuntimeStats(
        ActorLane lane,
        int mailboxCount,
        int readyQueueDepth,
        int overflowQueueDepth,
        int runningSlices,
        long rejectedSubmissions,
        long scheduleFailures,
        long passivationFailures,
        ActorRecycleStats recycle,
        boolean shutdown
) {

    /**
     * 一行摘要。我给它固定形状，是为了让监控上报不必自己拼字段、也便于 grep。
     */
    public String summary() {
        return "lane=" + lane
                + ", mailboxes=" + mailboxCount
                + ", readyQueue=" + readyQueueDepth
                + ", overflow=" + overflowQueueDepth
                + ", runningSlices=" + runningSlices
                + ", rejected=" + rejectedSubmissions
                + ", scheduleFailures=" + scheduleFailures
                + ", passivationFailures=" + passivationFailures
                + ", recycle[" + recycle.summary() + "]"
                + (shutdown ? ", shutdown=true" : "");
    }
}