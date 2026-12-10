package com.zyd.game.gameserver.event;

import com.zyd.game.gameserver.log.MainLogger;

/**
 * 进程内事件总线（同步）：{@link #COMMON_SYN} 是唯一的实例。
 *
 * <p><b>定位</b>：替换外部事件总线（{@code KuEventBus}）。本工程只用同步分发 ——
 * 原先那个「异步总线」{@code COMMON_ASYN} 从未被 {@code post} 过，且其线程池只服务它自己，
 * 已随外部构件一起删除。
 *
 * <p><b>用法</b>：订阅方在启动时 {@link #register(Object)}（方法上标 {@link Subscribe}），
 * 关闭时 {@link #unregister(Object)}；发布方调 {@link #post(Object)}。
 *
 * <p><b>并发</b>：分发在调用线程上同步执行；注册表是写时复制，分发期间不持锁
 * （细节见 {@link LocalEventBus}）。
 */
public enum EventBus {

    /** 同步事件总线（本工程唯一的总线）。 */
    COMMON_SYN("common_syn");

    private final String busName;

    private final LocalEventBus bus;

    EventBus(String busName) {
        this.busName = busName;
        this.bus = new LocalEventBus(busName, MainLogger.defaultLog);
    }

    /** 向本总线发布一条事件（同步执行所有匹配的处理器）。 */
    public void post(Object event) {
        bus.post(event);
    }

    /** 注册一个订阅者对象（扫描其 {@link Subscribe} 方法）。 */
    public void register(Object target) {
        bus.register(target);
    }

    /** 注销订阅者。 */
    public void unregister(Object target) {
        bus.unregister(target);
    }

    public String getBusName() {
        return busName;
    }

    /** 总线标识（日志用）。 */
    public String identifier() {
        return bus.identifier();
    }
}
