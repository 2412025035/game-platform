package com.zyd.game.gameserver.zone;

import com.zyd.game.gameserver.log.MainLogger;

import java.util.List;
import java.util.ListIterator;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * <b>监听器广播</b>：把"逐个通知 + 单个监听器抛异常不影响其它监听器 + 销毁阶段逆序"这三件事收在一处。
 *
 * <p><b>为什么值得抽出来</b>：区服与合服单元的通知逻辑相同，只是主体（{@code zoneId} /
 * {@code zoneResourceId}）与顺序不同。两处各写一遍的话，改一处忘另一处就会出现
 * "一侧吞异常、另一侧不吞"这种不对称 —— 那种缺陷在正常运行时看不出来，
 * 只在某个监听器抛异常时表现成"后面的监听器没被通知"。
 *
 * <p><b>两条被固化的语义</b>（都有用例）：
 * <ul>
 *   <li><b>单个监听器抛 {@code Throwable} 不影响其它监听器</b>：逐个 try/catch 并打 ERROR。
 *       不这样做的话，第一个抛异常（或 {@code Error}）的监听器会让后面全部收不到通知；</li>
 *   <li><b>就绪正序、销毁逆序</b>：销毁要按"最后初始化的最先销毁"，
 *       否则 A 依赖 B 时先销毁 B 会让 A 在销毁里碰到已释放的资源。</li>
 * </ul>
 *
 * <p><b>为什么不再包一层反射代理</b>：早先这里给每个监听器包一个动态代理，用来打"哪个回调被触发"的
 * 追踪日志、并检查 {@code before/after} 是否成对覆写。2026-12-01 收敛成
 * {@link ZoneLifecycleListener}（全部 {@code default} 空实现）之后，这两件事都不再需要：
 * 追踪日志只回答"有没有人订阅"，而 {@link #size()} 已经能回答；成对检查的告警也随空实现基类一起消失。
 * 少一层代理的直接好处是日志里不再出现 {@code $ProxyN}，失败信息能直接打出实现类名。
 *
 * <p><b>并发</b>：监听器列表是 {@link CopyOnWriteArrayList} —— 注册发生在启动期，
 * 通知发生在运行期（含热更），写少读多；通知期间注册不会让遍历抛
 * {@code ConcurrentModificationException}，也不会漏掉/重复通知同一个监听器。
 *
 * @param <T> 监听器接口类型
 */
public final class ListenerNotifier<T> {

    /** 一条通知动作（对单个监听器调用一个回调）。 */
    @FunctionalInterface
    public interface Callback<T> {

        void invoke(T listener);
    }

    private final List<T> listeners = new CopyOnWriteArrayList<T>();

    /** 日志前缀，例如 {@code "<ZoneRuntimeCoordinator>"}。 */
    private final String logTag;

    /**
     * @param logTag 日志前缀（带尖括号），用于区分是哪条广播链的通知
     */
    public ListenerNotifier(String logTag) {
        this.logTag = logTag;
    }

    /**
     * 注册监听器。
     *
     * @param listener 监听器实现；{@code null} 被忽略（调用方常常把可选依赖直接传进来）
     */
    public void add(T listener) {
        if (listener != null) {
            listeners.add(listener);
        }
    }

    /** 正序通知（就绪、配置变化）。 */
    public void forward(String callbackName, String subject, Callback<T> callback) {
        for (T listener : listeners) {
            notifySafely(callbackName, subject, listener, callback);
        }
    }

    /** 逆序通知（销毁）：最后注册/初始化的最先收到。 */
    public void reverse(String callbackName, String subject, Callback<T> callback) {
        for (ListIterator<T> iterator = listeners.listIterator(listeners.size()); iterator.hasPrevious();) {
            notifySafely(callbackName, subject, iterator.previous(), callback);
        }
    }

    /** 已注册数量（诊断/用例用）。 */
    public int size() {
        return listeners.size();
    }

    private void notifySafely(String callbackName, String subject, T listener, Callback<T> callback) {
        try {
            callback.invoke(listener);
        } catch (Throwable t) {
            // 必须 catch Throwable（不是 Exception）：监听器里的 Error 同样不该让后面的监听器失联。
            MainLogger.defaultLog.error("{} notify listener {} error! {} listenerClsName={}",
                    logTag, callbackName, subject, listener.getClass().getName(), t);
        }
    }
}
