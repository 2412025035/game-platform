package com.zyd.game.gameserver.event;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 标记一个<b>事件处理方法</b>：{@link LocalEventBus#register(Object)} 会扫描它，
 * {@code post(event)} 时按参数类型分发。
 *
 * <p><b>方法要求</b>：{@code public}、<b>恰好一个参数</b>（参数类型即订阅的事件类型）。
 * 不满足的方法不会被注册（也不会报错 —— 那是注解写错，注册时记一条 WARN 更好，
 * 见 {@link LocalEventBus} 的实现说明）。
 *
 * <p><b>优先级</b>：数值<b>大</b>的先执行（与旧实现一致）；同优先级按方法名排序，
 * 保证同一进程内多次运行顺序稳定（反射返回顺序不保证）。
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface Subscribe {

    /** 默认优先级。 */
    byte DEFAULT_PRIORITY = 0;

    byte priority() default DEFAULT_PRIORITY;
}
