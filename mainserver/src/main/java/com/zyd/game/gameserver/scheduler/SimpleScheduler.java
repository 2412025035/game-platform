package com.zyd.game.gameserver.scheduler;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * <b>按「应用级」注册一个周期作业的基类</b>：子类加 {@link Schedule} 声明周期，
 * {@link #init()} 时把作业交给 {@code ScheduleManagement}，{@link #destroy()} 时取消。
 *
 * <p><b>为什么是一个进程内共享的映射</b>：注册与取消分属启动/关闭两条路径，
 * 取消需要拿回当初注册返回的 {@link Future}。用类级映射而不是实例字段，是因为
 * 子类通常以单例形式存在、且 {@code destroy()} 可能由生命周期统一遍历调用。
 *
 * <p><b>并发</b>：映射用 {@link ConcurrentHashMap}。启动与关闭线程、以及多个子类的
 * 初始化可能并发（{@code UserAddictionKickOutScheduler} 的 init 在用户模块生命周期里）。
 * 普通 {@code HashMap} 在这种并发写下的表现是条目丢失或结构损坏，而不是抛异常 ——
 * 症状是「取消不掉作业、关服后仍在跑」。
 */
@Schedule
public abstract class SimpleScheduler {

    private final AtomicBoolean hadInit = new AtomicBoolean(false);

    private static final Map<SimpleScheduler, Future<?>> FUTURES = new ConcurrentHashMap<>();

    public void init() {
        init(SchedulerManager.Schedulor);
    }

    public void init(ScheduleManagement scheduleManagement) {
        if (!hadInit.compareAndSet(false, true)) {
            return;
        }
        Class<? extends SimpleScheduler> clazz = this.getClass();
        String className = clazz.getName();
        Schedule schedule = clazz.getAnnotation(Schedule.class);
        JobContext jobContext = new JobContext(() ->
        {
            try {
                scheduled();
            } catch (Throwable e) {
                // 带上子类类名：调度器会把异常记在「作业类型」维度上，不看类名分不清是哪个作业。
                throw new RuntimeException("<SimpleScheduler> scheduled() 抛异常，className=" + className, e);
            }
        }, schedule.type(), schedule.delay(),
                schedule.period(), schedule.timeUnit(), this);
        beforeRegister();
        Future<?> future = scheduleManagement.register(jobContext);
        FUTURES.put(this, future);
    }

    public void destroy() {
        if (!hadInit.compareAndSet(true, false)) {
            return;
        }
        Future<?> future = FUTURES.remove(this);
        if (future != null && !future.isCancelled()) {
            future.cancel(true);
        }
        afterCancel();
    }

    protected void beforeRegister() {}

    protected abstract void scheduled();

    protected void afterCancel() {}

}
