package com.zyd.game.gameserver.scheduler;

import java.lang.annotation.ElementType;
import java.lang.annotation.Inherited;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.util.concurrent.TimeUnit;

/**
 * 标记一个 {@link SimpleScheduler} 的调度方式。
 *
 * <p><b>定位</b>：自有实现，取代原先外部提供的同名注解。默认「固定延迟 30 秒」。
 *
 * <p><b>为什么默认是 {@link ScheduleType#WithFixedDelay}</b>：多数周期任务是「跑完再等」——
 * 固定频率在任务变慢时会堆积。确实需要按计划时刻跑的任务（计数/采样）显式写
 * {@code type = ScheduleType.AtFixedRate}。
 */
@Inherited
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
public @interface Schedule {

    ScheduleType type() default ScheduleType.WithFixedDelay;

    long delay() default 30L;

    long period() default 30L;

    TimeUnit timeUnit() default TimeUnit.SECONDS;
}
