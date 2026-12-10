package com.zyd.game.gameserver.event;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import org.slf4j.Logger;

/**
 * 进程内<b>同步</b>事件总线：注册对象、按方法参数类型分发。
 *
 * <p><b>定位</b>：替换外部事件总线（{@code KuEventBus} 及其反射注册 / 监控那一整套）。
 * 本工程真正用到的只有三件事：{@code registerByReflection}、{@code unregisterByReflection}、
 * {@code post}；异步总线（{@code COMMON_ASYN}）与事件监控采样从未被调用，随外部构件一起删除。
 *
 * <p><b>分发规则</b>：
 * <ul>
 *   <li>扫描 {@code public} 方法上带 {@link Subscribe} 且<b>恰好一个参数</b>的处理器；</li>
 *   <li>参数类型 {@code isInstance(event)} 才调用（父类/接口参数也会收到子类事件）；</li>
 *   <li>按 {@link Subscribe#priority()} <b>降序</b>；同优先级按「类名 + 方法名」排序，
 *       保证顺序稳定（反射顺序不保证）；</li>
 *   <li>单个处理器抛异常<b>只记日志并继续</b>分发下一个 —— 事件总线不能因为一个订阅者
 *       把其它订阅者与业务主流程带崩。</li>
 * </ul>
 *
 * <p><b>并发</b>：注册表用 {@link CopyOnWriteArrayList}（注册/注销是启动/关闭期操作，
 * 分发是热路径）；处理器表按类缓存，用 {@link ConcurrentHashMap}。
 * {@code post} 期间不持锁，处理器里再注册/注销是安全的。
 *
 * <p><b>边界</b>：同步执行 —— 处理器耗时就是 {@code post} 的耗时。需要异步的处理器
 * 自己投递到线程池，不要在总线上加异步模式（那会让「谁在什么线程上跑」变得不可读）。
 */
final class LocalEventBus {

    private final String identifier;

    private final Logger logger;

    private final CopyOnWriteArrayList<Object> targets = new CopyOnWriteArrayList<Object>();

    private final ConcurrentHashMap<Class<?>, List<Handler>> handlersByClass =
            new ConcurrentHashMap<Class<?>, List<Handler>>();

    LocalEventBus(String identifier, Logger logger) {
        this.identifier = identifier;
        this.logger = logger;
    }

    String identifier() {
        return identifier;
    }

    /** 注册（幂等：同一个对象重复注册只保留一份）。 */
    void register(Object target) {
        if (target == null) {
            return;
        }
        handlersOf(target.getClass());
        targets.addIfAbsent(target);
    }

    /** 注销；未注册时什么也不做。 */
    void unregister(Object target) {
        if (target != null) {
            targets.remove(target);
        }
    }

    /** 同步分发一条事件。 */
    void post(Object event) {
        if (event == null) {
            return;
        }
        for (Object target : targets) {
            for (Handler handler : handlersOf(target.getClass())) {
                if (!handler.parameterType.isInstance(event)) {
                    continue;
                }
                try {
                    handler.method.invoke(target, event);
                } catch (InvocationTargetException e) {
                    logger.error("<EventBus> 事件处理器抛异常，继续分发：bus={} target={} method={} event={}",
                            identifier, target.getClass().getName(), handler.method.getName(),
                            event.getClass().getName(), e.getCause());
                } catch (Throwable t) {
                    logger.error("<EventBus> 事件处理器无法调用：bus={} target={} method={} event={}",
                            identifier, target.getClass().getName(), handler.method.getName(),
                            event.getClass().getName(), t);
                }
            }
        }
    }

    private List<Handler> handlersOf(Class<?> type) {
        List<Handler> cached = handlersByClass.get(type);
        if (cached != null) {
            return cached;
        }
        List<Handler> handlers = new ArrayList<Handler>();
        for (Method method : type.getMethods()) {
            Subscribe subscribe = method.getAnnotation(Subscribe.class);
            if (subscribe == null) {
                continue;
            }
            if (method.getParameterCount() != 1) {
                logger.warn("<EventBus> @Subscribe 方法必须恰好一个参数，已忽略：target={} method={} 参数个数={}",
                        type.getName(), method.getName(), method.getParameterCount());
                continue;
            }
            method.setAccessible(true);
            handlers.add(new Handler(method, subscribe.priority()));
        }
        handlers.sort(Comparator
                .comparingInt((Handler handler) -> (int) handler.priority).reversed()
                .thenComparing(handler -> handler.method.getDeclaringClass().getName())
                .thenComparing(handler -> handler.method.getName()));
        List<Handler> immutable = List.copyOf(handlers);
        handlersByClass.putIfAbsent(type, immutable);
        return handlersByClass.get(type);
    }

    private static final class Handler {

        private final Method method;

        private final byte priority;

        private final Class<?> parameterType;

        private Handler(Method method, byte priority) {
            this.method = method;
            this.priority = priority;
            this.parameterType = method.getParameterTypes()[0];
        }
    }
}
