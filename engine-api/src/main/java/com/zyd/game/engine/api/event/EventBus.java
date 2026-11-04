package com.zyd.game.engine.api.event;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 轻量级事件总线。我做成"按事件类型匹配"的发布-订阅，而不是让订阅者自己过滤。
 * <p>
 * 我用 {@link #registerByReflection(Object)} 扫描标注了 {@link Subscribe} 的方法，
 * 自动注册为事件订阅者。发布事件时匹配事件类型并委托给 {@link EventDispatcher} 分发。
 * <p>
 * 我用 {@link CopyOnWriteArrayList} 存订阅者：注册/注销远少于发布，读多写少正合适。
 *
 * @see Subscribe
 * @see EventSubscriber
 * @see EventDispatcher
 */
public class EventBus {

    private final String id;
    private final EventDispatcher dispatcher;
    private final List<EventSubscriber> subscribers = new CopyOnWriteArrayList<>();

    public EventBus(String id, EventDispatcher dispatcher) {
        this.id = id;
        this.dispatcher = dispatcher;
    }

    public void post(Object event) {
        List<EventSubscriber> matched = new ArrayList<>();
        for (EventSubscriber sub : subscribers) {
            if (sub.getEventType().isInstance(event)) {
                matched.add(sub);
            }
        }
        if (!matched.isEmpty()) {
            dispatcher.dispatch(event, matched.iterator());
        }
    }

    /**
     * 通过反射扫描 @Subscribe 注册订阅者。我只接受"单参数方法"：多参数在分发时无法无歧义地喂值。
     */
    public void registerByReflection(Object listener) {
        for (Method method : listener.getClass().getMethods()) {
            if (method.isAnnotationPresent(Subscribe.class)) {
                Class<?>[] paramTypes = method.getParameterTypes();
                if (paramTypes.length == 1) {
                    subscribers.add(new EventSubscriber(listener, method, paramTypes[0]));
                }
            }
        }
    }

    public void register(Object listener) {
        registerByReflection(listener);
    }
}