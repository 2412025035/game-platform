package com.zyd.game.gameserver.scheduler;

/**
 * 一次注册的监控上下文：记「计划开始时刻」与异常，供监控实现算延迟/耗时。
 *
 * <p><b>定位</b>：替换外部 {@code ScheduleMonitorContext}。字段与语义保持：
 * {@code registerFinishTimeNS} 是<b>计划开始时刻</b>（注册完成 + delay，见子类），
 * {@code jobType} 是监控聚合键，{@code throwable} 是任务抛出的异常（供扩展）。
 *
 * <p><b>并发</b>：注册线程写 {@code registerFinishTimeNS}，执行线程读；字段用 {@code volatile}。
 */
class ScheduleMonitorContext {

    protected volatile long registerFinishTimeNS;

    protected final String jobType;

    protected volatile Throwable throwable;

    ScheduleMonitorContext() {
        this(null);
    }

    ScheduleMonitorContext(String jobType) {
        this.jobType = jobType;
    }

    long getRegisterFinishTimeNS() {
        return registerFinishTimeNS;
    }

    String getJobType() {
        return jobType;
    }

    Throwable getThrowable() {
        return throwable;
    }

    /** 注册完成后调用；默认把「计划开始时刻」记为当前时刻（子类可加 delay）。 */
    protected void setRegisterFinish() {
        this.registerFinishTimeNS = System.nanoTime();
    }

    protected void setThrowable(Throwable throwable) {
        this.throwable = throwable;
    }
}
