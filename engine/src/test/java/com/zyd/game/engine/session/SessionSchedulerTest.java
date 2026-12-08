package com.zyd.game.engine.session;

import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

import org.junit.Test;

import com.zyd.game.engine.core.ThreadUsageTracker;

/**
 * backlog 第 15 条第一个切片的判据：{@link SessionScheduler} 只依赖
 * {@link ThreadUsageTracker}，不再持有 {@code GameServerEngine}。
 *
 * <p>
 * <b>这条用例能挡住什么</b>：改造前构造函数签名是 {@code SessionScheduler(GameServerEngine)}，
 * 想验它必须先把整套引擎拉起来（配置、传输层、扩展扫描），于是"调度器本身是否正常启停"
 * 这件事从来没有独立用例 —— 失败时也分不清是调度器坏了还是引擎没起来。
 * 现在直接 {@code new SessionScheduler(new ThreadUsageTracker())} 就能测。
 *
 * <p>
 * <b>1:1 敏感性验证</b>：把构造函数改回接收 {@code GameServerEngine}（或让
 * {@code _executeOnce} 重新通过引擎取记账表），本类的编译就会失败 —— 判据是"用例里不出现
 * {@code new GameServerEngine()} 也能跑通"，编译失败正是这个约束的表现。
 *
 * <p>
 * 并发约定：调度线程由本类自己创建；用例只等 latch 与终止，不假设调度线程的启动时机。
 */
public class SessionSchedulerTest {

    @Test
    public void schedulesAndRunsWithoutAnEngine() throws Throwable {
        ThreadUsageTracker tracker = new ThreadUsageTracker();
        SessionScheduler scheduler = new SessionScheduler(tracker);
        scheduler.execute();
        try {
            final CountDownLatch ran = new CountDownLatch(1);
            scheduler.schedule(new SessionScheduler.SessionScheduleCommand(
                    SessionScheduler.SessionScheduleType.Once, ran::countDown, 0, 0, TimeUnit.MILLISECONDS));
            assertTrue("调度器启动后必须能执行一次性任务", ran.await(5, TimeUnit.SECONDS));
        } finally {
            scheduler.rollback();
        }
    }

    @Test
    public void rollbackShutsTheSchedulerDown() throws Throwable {
        ThreadUsageTracker tracker = new ThreadUsageTracker();
        SessionScheduler scheduler = new SessionScheduler(tracker);
        scheduler.execute();
        scheduler.rollback();
        try {
            scheduler.schedule(new SessionScheduler.SessionScheduleCommand(
                    SessionScheduler.SessionScheduleType.Once, () -> {
                    }, 0, 0, TimeUnit.MILLISECONDS));
            fail("回滚之后调度器必须拒绝新任务（否则关闭时会漏线程）");
        } catch (RejectedExecutionException expected) {
            // 期望路径
        }
    }
}
