package com.zyd.game.base.util;

import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 线程工厂：给线程起<b>可读的名字</b>，便于线程转储与日志归因。
 *
 * <p><b>为什么不用默认工厂</b>：默认名字是 {@code pool-1-thread-1}，出问题（死锁、占满 CPU）时
 * 线程转储里看不出是哪个子系统。旧实现来自外部工具类，本类只保留「按前缀编号」这一种用法。
 *
 * <p><b>daemon</b>：默认<b>非守护</b>线程 —— 与 {@link java.util.concurrent.Executors#defaultThreadFactory()}
 * 一致；进程退出应由关服流程显式停池，而不是靠守护线程被 JVM 直接砍掉。
 *
 * <p><b>并发</b>：返回的工厂内部用 {@link AtomicInteger} 编号，可被多个线程安全调用。
 */
public final class Threads {

    private Threads() {
    }

    /**
     * 创建一个线程工厂：线程名为 {@code namePrefix-N}（N 从 1 开始）。
     *
     * @param namePrefix 线程名前缀，例如 {@code "<EventBus common_asyn>"}
     */
    public static ThreadFactory namedFactory(String namePrefix) {
        final String prefix = namePrefix == null ? "zyd" : namePrefix;
        final AtomicInteger sequence = new AtomicInteger();
        return runnable -> {
            Thread thread = new Thread(runnable, prefix + "-" + sequence.incrementAndGet());
            thread.setDaemon(false);
            return thread;
        };
    }
}
