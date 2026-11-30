package com.zyd.game.engine.session;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

import com.zyd.game.engine.api.log.LogContext;

/**
 * 日志链路跨"引擎 → actor"这一跳的端到端用例（真实 actor runtime，不是用替身）。
 *
 * <p>
 * <b>为什么必须有这一条</b>：{@code LogContextTest} 只证明 {@code wrap} 这个机制本身对，
 * 不证明<b>引擎真的在那一跳上用了它</b>。而这一跳恰好是链路最容易断的地方：
 * 业务代码跑在 actor 的虚拟线程上，虚拟线程<b>不继承</b>线程局部变量（JEP 444），
 * 所以"不 wrap"的表现是"业务日志全都没有 traceId"—— 不报错、不告警，
 * 只在接入日志收集之后才发现查不出关联。
 *
 * <p>
 * <b>覆盖范围（不要高估）</b>：
 * <ul>
 *   <li><b>覆盖</b>：{@code SessionRequestLane.submitCritical} / {@code submitNonCritical}
 *       两条入口把提交方的字段带进 actor 线程；以及"没有上下文的提交不会继承上一个任务的字段"。</li>
 *   <li><b>不覆盖</b>：入站消息的入口（{@code AbstractInboundHandler#processOneMessage} 生成 traceId）
 *       与定时器那两条跳线 —— 前者要 {@code GameServerEngine}（构造它就会读配置、起事件总线，
 *       而且进程级 actor runtime 一旦关闭就不可重启，会污染同 JVM 的其它用例），
 *       后者要一个已启动的 {@code SessionScheduler}。它们与这里用的是同一个
 *       {@link LogContext#wrap} / {@link LogContext#setSession}，属于"接线点"而不是"新机制"。</li>
 * </ul>
 *
 * <p>
 * 注意：与 {@code SessionRequestLaneTest} 一样，用例<b>刻意不调用</b>
 * {@code ActorRuntimeControl.shutdownGracefully()} —— 那会把进程级 runtime 永久关掉。
 */
public class TracePropagationTest {

    /** 本用例专用的会话 id，避免与其它用例共享邮箱。 */
    private static final int SESSION_ID_KEY = 515151;

    @Test
    public void criticalSubmissionCarriesTheCallersLogContextIntoTheActorThread() throws Exception {
        LogContext.Snapshot previous = LogContext.openTrace(SESSION_ID_KEY, 7);
        try {
            final String expectedTraceId = LogContext.get(LogContext.TRACE_ID);
            final AtomicReference<String> seenTraceId = new AtomicReference<String>();
            final AtomicReference<String> seenSessionKey = new AtomicReference<String>();
            final AtomicReference<String> seenMsgType = new AtomicReference<String>();
            final CountDownLatch done = new CountDownLatch(1);

            SessionRequestLane.submitCritical(SESSION_ID_KEY, new Runnable() {
                @Override
                public void run() {
                    seenTraceId.set(LogContext.get(LogContext.TRACE_ID));
                    seenSessionKey.set(LogContext.get(LogContext.SESSION_KEY));
                    seenMsgType.set(LogContext.get(LogContext.MSG_TYPE));
                    done.countDown();
                }
            });

            assertTrue("lane 未在超时内排空", done.await(30, TimeUnit.SECONDS));
            assertEquals("业务线程上必须看得到提交方的 traceId", expectedTraceId, seenTraceId.get());
            assertEquals(String.valueOf(SESSION_ID_KEY), seenSessionKey.get());
            assertEquals("7", seenMsgType.get());
        } finally {
            LogContext.restore(previous);
        }
    }

    /**
     * 会话事件（关闭 / 空闲）走的是 {@code submitNonCritical}，同样是跨线程的一跳。
     */
    @Test
    public void nonCriticalSubmissionCarriesTheCallersLogContextToo() throws Exception {
        LogContext.Snapshot previous = LogContext.openTrace(SESSION_ID_KEY + 1, 8);
        try {
            final String expectedTraceId = LogContext.get(LogContext.TRACE_ID);
            final AtomicReference<String> seenTraceId = new AtomicReference<String>();
            final CountDownLatch done = new CountDownLatch(1);

            SessionRequestLane.submitNonCritical(SESSION_ID_KEY + 1, new Runnable() {
                @Override
                public void run() {
                    seenTraceId.set(LogContext.get(LogContext.TRACE_ID));
                    done.countDown();
                }
            });

            assertTrue("lane 未在超时内排空", done.await(30, TimeUnit.SECONDS));
            assertEquals("事件分发线程上必须看得到提交方的 traceId", expectedTraceId, seenTraceId.get());
        } finally {
            LogContext.restore(previous);
        }
    }

    /**
     * 关键的一条：上一条请求的字段<b>不能</b>留给下一条。
     * <p>
     * 同一个会话的消息串行且 FIFO（{@code SessionRequestLaneTest} 守的那条不变量），
     * 所以第二条任务一定在第一条之后执行。第二条的提交方（本用例线程）没有上下文，
     * 它必须看到"什么都没有"—— 如果看到第一条的 traceId，说明字段在 actor 线程上残留了，
     * 收集端就会把两次不同的请求串成一条链路。
     */
    @Test
    public void submissionWithoutContextDoesNotInheritThePreviousTasksFields() throws Exception {
        final AtomicReference<String> seenByFirst = new AtomicReference<String>();
        final AtomicReference<String> seenBySecond = new AtomicReference<String>();
        final CountDownLatch firstDone = new CountDownLatch(1);
        final CountDownLatch secondDone = new CountDownLatch(1);

        LogContext.Snapshot previous = LogContext.openTrace(SESSION_ID_KEY + 2, 9);
        try {
            SessionRequestLane.submitCritical(SESSION_ID_KEY + 2, new Runnable() {
                @Override
                public void run() {
                    seenByFirst.set(LogContext.get(LogContext.TRACE_ID));
                    firstDone.countDown();
                }
            });
            assertTrue(firstDone.await(30, TimeUnit.SECONDS));
        } finally {
            LogContext.restore(previous);
        }

        assertTrue("第一条任务应当看到提交方的 traceId", seenByFirst.get() != null);

        SessionRequestLane.submitCritical(SESSION_ID_KEY + 2, new Runnable() {
            @Override
            public void run() {
                seenBySecond.set(LogContext.get(LogContext.TRACE_ID));
                secondDone.countDown();
            }
        });
        assertTrue(secondDone.await(30, TimeUnit.SECONDS));

        assertNull("没有上下文的提交不能继承上一个任务的 traceId（否则两次请求会被串成一条）",
                seenBySecond.get());
    }
}
