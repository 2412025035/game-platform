package com.zyd.game.misc.room.core;

/**
 * 一次性计时器端口。
 *
 * <p><b>契约</b>：{@code task} 必须在房间的串行上下文里执行（真实实现由 runtime 层包装成
 * 「到期后投递回房间 actor」；用例里由手动调度器同步执行）。实现不得在调度线程上直接回调房间。
 */
public interface TimerScheduler {

    /**
     * 注册一个一次性任务。
     *
     * @param delayMillis 延迟毫秒
     * @param task        到期任务（在房间串行上下文执行）
     * @return 句柄，可取消
     */
    TimerHandle scheduleOnce(long delayMillis, Runnable task);

    /** 计时器句柄。 */
    interface TimerHandle {
        /** 取消；重复取消无副作用。 */
        void cancel();
    }

    /** 为一个房间创建计时器端口（生产实现接入 scheduler；用例里返回手动调度器）。 */
    @FunctionalInterface
    interface Factory {
        /**
         * @param ownerId 归属 id（通常是房号），实现可据此命名任务、便于排查
         * @return 该房间专属的计时器端口
         */
        TimerScheduler create(String ownerId);
    }
}
