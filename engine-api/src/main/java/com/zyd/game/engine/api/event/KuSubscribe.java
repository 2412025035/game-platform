package com.zyd.game.engine.api.event;

import java.lang.annotation.*;

/**
 * 事件订阅注解。我用它把"这个方法订阅什么事件"写在签名旁边，注册时靠反射读它。
 * <p>
 * 被标注的方法必须只有一个参数，参数类型即为订阅的事件类型。
 * 使用示例：
 * <pre>
 * &#64;KuSubscribe
 * public void onSessionClose(SessionCloseEvent event) {
 *     // 处理会话关闭事件
 * }
 * </pre>
 *
 * @see KuEventBus
 * @see KuSubscriber
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface KuSubscribe {
}