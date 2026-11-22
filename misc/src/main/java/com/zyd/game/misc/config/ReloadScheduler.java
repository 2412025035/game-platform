package com.zyd.game.misc.config;

/**
 * <b>周期刷新配置的调度端口</b>：本模块不认识任何调度框架。
 *
 * <p><b>为什么不用现成的调度接口</b>：本仓库现成的 {@code IKuScheduleManagement} 来自外部工具库
 * （{@code utils} 构件）。如果 {@code misc} 直接依赖它，就把外部构件引进了公共层 ——
 * 而 {@code misc} 的约束是<b>公共层不认识引擎与角色</b>（见 {@code misc/pom.xml} 与
 * {@code MiscClasspathIsolationTest}）。所以这里定义一个最小端口，由<b>组合根</b>适配：
 * 游戏服把 {@code SchedulerManager.Schedulor} 包一层，其它角色（发布进程 / GM）可以给
 * {@code ScheduledExecutorService} 的适配，或者干脆不调度、只在收到管理命令时手动 {@code reload()}。
 *
 * <p><b>为什么是"上一次结束后再等 period"而不是"固定频率"</b>：既有实现用的是
 * {@code KuScheduleType.WithFixedDelay}，这里保持同一语义。两者在正常情况下看不出差别
 * （一次刷新只有两条 SELECT），差别出现在<b>库很慢</b>时：固定频率会让下一次刷新在上一次还没结束时
 * 就排队进来，两次刷新同时压同一个已经变慢的库；固定延迟则天然不会重叠。
 * 配置刷新的价值是"最终跟上"，不是"严格每 30 秒一次"，所以选前者。
 *
 * <p><b>契约</b>：
 * <ul>
 *   <li>{@link #scheduleWithFixedDelay} 立即返回句柄，<b>不要在调用线程上跑任务</b>；</li>
 *   <li>任务体内抛异常不能杀死后续周期（实现方负责 catch 并记录）；</li>
 *   <li>返回的 {@link Handle#cancel()} 必须幂等，且在任务正在执行时调用也不能死锁；</li>
 *   <li>周期单位是<b>秒</b>（配置刷新的粒度就是秒级，外部实现也是 30 秒）。</li>
 * </ul>
 *
 * <p><b>并发</b>：实现必须允许多次 {@code schedule} 与 {@code cancel} 并发调用。
 */
public interface ReloadScheduler {

    /**
     * 上一次执行结束后再等 {@code periodSeconds} 秒调度下一次；返回句柄用于停止。
     *
     * @param task          刷新任务（内部自己处理异常）
     * @param periodSeconds 周期（秒），必须 &gt; 0
     */
    Handle scheduleWithFixedDelay(Runnable task, long periodSeconds);

    /** 一个已提交的周期任务。 */
    interface Handle {

        /** 停止后续调度；<b>幂等</b>。已在执行的那一次不保证被打断。 */
        void cancel();
    }
}
