/**
 * <b>周期作业的注册与监控</b>：把「多久跑一次」与「跑的时候记什么数」分开。
 *
 * <p><b>两条注册路径，不要混用</b>：
 * <ul>
 *   <li>{@link com.zyd.game.gameserver.scheduler.SimpleScheduler} —— 应用级作业（整个进程一份），
 *       子类用 {@code @Schedule} 声明周期；</li>
 *   <li>{@link com.zyd.game.gameserver.scheduler.ScheduleManagement} 直接注册 —— 需要逐次决定
 *       周期或按分片键串行的作业（例如在线用户的周期清理）。</li>
 * </ul>
 * {@code ZoneResourceScheduler}（按合服单元各起一份）已于 2026-11-24 删除：全仓没有子类，
 * 留着只会让人以为「按单元调度的能力已经在了」。
 *
 * <p><b>监控为什么包在调度器外面</b>：{@link com.zyd.game.gameserver.scheduler.MonitoredScheduleManagement}
 * 在 {@code register} 时就记下计划开始时刻，并在任务体外面 try/finally 计时 ——
 * 任务自己抛异常也能记到执行耗时。写入任务体里会漏掉异常路径，而异常路径的耗时恰恰最需要看。
 *
 * <p><b>指标口径只有一份</b>：{@link com.zyd.game.gameserver.scheduler.SchedulerJobMonitor}
 * 定义的键（提交/完成/失败/耗时）是唯一出口，指标后端由部署方决定。
 * 不要在这里另加一套计数器 —— 两套统计迟早会对不上，而对不上时没人知道该信哪个。
 *
 * <p><b>并发</b>：注册可以从任意线程发起；{@code ShardingSchedulerManagement} 只读数组按下标分发，
 * 每个分片内部是单线程调度器，因此「同一分片键的任务一前一后」由结构保证，不靠额外加锁。
 */
package com.zyd.game.gameserver.scheduler;