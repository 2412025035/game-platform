package com.zyd.game.actor.pool.internal;

import com.zyd.game.actor.pool.ActorRecycleStats;
import com.zyd.game.actor.pool.ActorRuntimeProfile;

import java.util.Collection;

/**
 * {@link ActorRuntimeObservability} 需要 runtime 提供的东西。我把它抽成接口，好让观测面不必认识整个运行时。
 * <p>
 * <b>为什么是接口而不是直接持有 {@link ActorRuntime}</b>：这是本项目拆协作者的既有做法
 * （{@link ActorMailboxInventoryPort} / {@link ActorRuntimeMailboxRecyclerPort} 同理）——
 * 接口方法数就是这次拆分的<b>耦合账单</b>，写出来才能评估。反向依赖为零：
 * 观测面不认识 runtime 的窗口、队列、dispatcher，runtime 也不认识观测面的计数器。
 * <p>
 * <b>账单：7 个成员</b>（模块约定：超过 ~8 个就要重新想）。为什么不能再合并：
 * <ul>
 *   <li>{@link #mailboxCount()} / {@link #readyQueueDepth()} / {@link #overflowQueueDepth()}：
 *       三个不同结构的深度，合并只能靠"传一个只服务观测的值对象"，那会把账单从
 *       "3 个可读方法"换成"1 个方法 + 1 个新类型"，读者更绕；</li>
 *   <li>{@link #runningSlices()}：<b>一个方法同时服务"计数"与"逐个告警"</b>
 *       （{@code snapshot()} 要它的 size，{@code warnSlowSlices()} 要遍历它）——
 *       这是本接口唯一一处"顺带解决两个需求"的成员，刻意保留；</li>
 *   <li>{@link #recycleStats()}：由 runtime 组装（它同时持有回收器读数与
 *       {@code recycledMailboxes}），观测面只读结果 —— 否则观测面要认识回收器，
 *       那就成了"观测面依赖回收器"，而不是"观测面依赖 runtime 的一小块读数"。</li>
 * </ul>
 * <p>
 * <b>并发约定</b>：所有方法都可能在监控线程（{@code snapshot()}）或看门狗线程
 * （{@code warnSlowSlices()}）上被调用，与提交/执行线程并发。因此实现必须只做
 * 无锁读或并发结构读取（{@code ConcurrentHashMap.size()}、{@code LinkedBlockingDeque.size()}
 * 这类），不得进入需要外部同步的复合操作。
 */
public interface ActorRuntimeObservabilityPort {
    /**
     * 本 runtime 的档位。我把它放进端口，好让快照能标识来源。
     */
    ActorRuntimeProfile profile();

    /**
     * 当前邮箱数。我提醒它约等于活跃 actor 数：邮箱被摘除后就不算了。
     */
    int mailboxCount();

    /**
     * 中央 ready 队列深度。我直接读队列大小，不额外维护计数。
     */
    int readyQueueDepth();

    /**
     * 溢出队列深度。我明确它正常应接近 0：非零说明 ready 队列已经不够用了。
     */
    int overflowQueueDepth();

    /**
     * 正在执行时间片的邮箱集合。我把它交出去，让观测面能算"窗口用了多少"。
     * <p>
     * <b>返回的是活视图，不是快照</b>：调用期间集合内容会变化（这正是它有用的原因 ——
     * 告警要看到"此刻还在跑"的）。调用方<b>只读</b>，不得增删元素。
     * <p>
     * 元素类型是 {@link ActorMailbox}：观测面要读它的开始时间与限流标记，
     * 这两件事只能问邮箱自己（见 {@link ActorMailbox#sliceStartedAtMillis()} /
     * {@link ActorMailbox#tryMarkSlowSliceWarned(long, long)}）。
     */
    Collection<ActorMailbox> runningSlices();

    /**
     * 回收面的读数（回收器侧的 5 个计数 + {@code recycledMailboxes}）。我要求它们合起来读才有意义。
     * <p>
     * 由 runtime 组装：它同时持有回收器与"因策略判定通过而摘除"的计数，
     * 而这两者缺一个都读不出"回收有没有在动"。
     */
    ActorRecycleStats recycleStats();

    /**
     * runtime 是否已关闭。我让快照据此标注"这些数是关闭前的累计值"。
     */
    boolean isShutdown();
}
