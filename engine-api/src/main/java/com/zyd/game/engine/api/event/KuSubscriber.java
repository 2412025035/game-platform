package com.zyd.game.engine.api.event;

import java.lang.reflect.Method;

/**
 * 事件订阅者：我把"监听对象 + 回调方法 + 事件类型"打包成一个值，分发时不必再反射查找。
 * <p>
 * 由 {@link KuEventBus} 在注册时通过反射创建，
 * 事件分发时通过 {@link #dispatchEvent(Object)} 反射调用回调方法。
 *
 * @see KuEventBus
 * @see KuSubscribe
 */
public class KuSubscriber {

    private final Object listener;
    private final Method method;
    private final Class<?> eventType;

    public KuSubscriber(Object listener, Method method, Class<?> eventType) {
        this.listener = listener;
        this.method = method;
        this.eventType = eventType;
    }

    public void dispatchEvent(Object event) {
        try {
            method.invoke(listener, event);
        } catch (Exception e) {
            throw new RuntimeException("Event dispatch failed: " + method.getName(), e);
        }
    }

    public Class<?> getEventType() {
        return eventType;
    }
}