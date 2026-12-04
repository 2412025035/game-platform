package com.zyd.game.engine.session;

/**
 * <b>测试钩子</b>：让用例同步推进一次「会话处理任务」。
 *
 * <h2>为什么需要它</h2>
 * {@code closeSessionAsync} 只把会话放进待关闭队列，真正关闭由 {@link SessionScheduler}
 * 的<b>单个线程</b>按 500ms 周期执行（{@link SessionManager#closeSession()}）。
 * 用例若只等时钟，机器被压满时会出现「5 秒内没轮到那一次 tick」的假红
 * （2026-12-03 全量回归实测一次；单独重跑 5/5 绿）。
 *
 * <p>本钩子调用的是<b>同一段</b> {@code closeSession()}：与定时任务并发是安全的
 * （待关闭队列是复制 + 清空同一临界区，每个任务只被一个批次取走）。
 *
 * <p><b>为什么放在测试树里</b>：生产侧只把 {@code closeSession()} 放宽到包内可见，
 * 不扩大公开 API；这个包装类只存在于 {@code test-classes}。
 */
public final class SessionManagerTestHooks {

    private SessionManagerTestHooks() {
    }

    /**
     * 同步处理一批待关闭的会话（生产上是 500ms 周期任务在做的事）。
     *
     * @param manager 目标会话管理器（与定时任务并发调用安全）
     */
    public static void drainPendingSessionCloses(SessionManager manager) {
        manager.closeSession();
    }
}
