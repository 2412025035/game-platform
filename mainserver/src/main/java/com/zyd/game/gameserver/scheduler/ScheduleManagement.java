package com.zyd.game.gameserver.scheduler;

import java.util.concurrent.Future;

/**
 * 调度器门面：启动 / 关闭 / 注册。
 *
 * <p><b>定位</b>：替换外部 {@code ScheduleManagement}。实现有两层：
 * {@link SimpleScheduleManagement}（裸线程池）与 {@link MonitoredScheduleManagement}（加监控），
 * 组合由 {@link SchedulerFactory} 完成。
 *
 * <p><b>生命周期</b>：{@link #start()} 之前 {@link #register} 也可以调用（实现会自行启动），
 * 但关服流程约定是「先 start 再注册任务，最后 shutdown」。
 */
public interface ScheduleManagement {

    /** 启动（幂等）。 */
    void start();

    /** 立即关闭：取消未执行的任务，已在执行的不等待。 */
    void shutdown();

    /** 优雅关闭：不再接新任务，等待已提交任务结束（有上限）。 */
    void shutdownGracefully();

    /**
     * 注册一个任务。
     *
     * @return 可用于取消的 {@link Future}；调用方负责在销毁路径上 {@code cancel}
     */
    Future<?> register(JobContext jobContext);
}
