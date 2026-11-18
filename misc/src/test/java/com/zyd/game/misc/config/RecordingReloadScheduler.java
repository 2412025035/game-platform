package com.zyd.game.misc.config;

import java.util.ArrayList;
import java.util.List;

/**
 * 记录型 {@link ReloadScheduler}：不真的起线程，只记下"什么时候被要求调度、周期是多少"，
 * 并允许用例手动触发一次任务（用来验证周期任务的异常语义）。
 *
 * <p><b>为什么不在用例里用真调度器</b>：真调度器会让用例依赖"等 30 秒"，既慢又不稳；
 * 而本模块要测的是<b>缓存的语义</b>（先 reload 再调度、周期任务吞异常），不是调度器实现。
 * 调度器适配是各角色组合根的事，那里各自有用例。
 *
 * <p><b>并发</b>：不是线程安全的，只给单线程用例用。
 */
final class RecordingReloadScheduler implements ReloadScheduler {

    private final List<String> events;

    private final List<Long> periods = new ArrayList<Long>();

    private final List<RecordingHandle> handles = new ArrayList<RecordingHandle>();

    private Runnable lastTask;

    RecordingReloadScheduler(List<String> events) {
        this.events = events;
    }

    @Override
    public Handle scheduleWithFixedDelay(Runnable task, long periodSeconds) {
        if (events != null) {
            events.add("schedule");
        }
        periods.add(periodSeconds);
        lastTask = task;
        RecordingHandle handle = new RecordingHandle();
        handles.add(handle);
        return handle;
    }

    /** 手动触发最近一次提交的任务（模拟调度器到点）。 */
    void runLastTask() {
        if (lastTask == null) {
            throw new IllegalStateException("还没有提交过任务");
        }
        lastTask.run();
    }

    List<Long> periods() {
        return periods;
    }

    RecordingHandle handle(int index) {
        return handles.get(index);
    }

    /** 记录 {@code cancel()} 被调了几次，用于断言幂等与"重启会取消旧句柄"。 */
    static final class RecordingHandle implements Handle {

        private int cancelCount;

        @Override
        public void cancel() {
            cancelCount++;
        }

        int cancelCount() {
            return cancelCount;
        }
    }
}
