package com.zyd.game.engine.api.log;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;
import org.slf4j.MDC;

/**
 * {@link LogContext} 的用例：契约字段名、跨线程传播、"不残留"。
 *
 * <p>
 * <b>我为什么写这些用例</b>：链路字段是"日志收集端能不能把一次请求串起来"的唯一依据，
 * 而它失效的方式全是<b>静默</b>的 —— 字段为空时日志照样输出，只是收集端查不出关联。
 * 所以这里守三条：① 字段名（契约）；② 跨线程真的带过去了；③ 用完真的清干净了
 * （IO 线程 / actor 线程都是复用的，残留会把两个请求串成一条）。
 *
 * <p>
 * <b>覆盖范围（我先说清，别高估）</b>：只覆盖 {@link LogContext} 本身。
 * "引擎在哪几跳上调用了它"由 engine 模块的 {@code TracePropagationTest} 覆盖
 * （那一跳要真实 actor runtime，本模块起不来）。
 *
 * <p>
 * <b>并发约定</b>：我要求每个用例都在 {@code finally} 里还原，保证不污染同 JVM 的其它用例
 * （JUnit 默认单线程，但工作线程是显式起的）。
 */
public class LogContextTest {

    /**
     * 三个字段名我按<b>对外契约</b>对待：收集端的 layout 按它们取值
     * （{@code %X{traceId}} 之类），改名会让对方静默取到空值。
     * <p>
     * 这条用例看着像"断言常量等于字面量"，但我要的就是这个：改名必须先改这里，
     * 也就是把"收集端静默失效"变成一次<b>显式</b>的决定。同理见
     * {@code EngineLogger.LOGGER_NAME_PREFIX}（日志器名）与系统属性键。
     */
    @Test
    public void theThreeFieldNamesAreFrozenContract() {
        assertEquals("traceId", LogContext.TRACE_ID);
        assertEquals("sessionKey", LogContext.SESSION_KEY);
        assertEquals("msgType", LogContext.MSG_TYPE);
    }

    @Test
    public void openTraceFillsTheThreeContractFields() {
        LogContext.Snapshot previous = LogContext.openTrace(1234, 7);
        try {
            assertNotNull("openTrace 必须生成 traceId", LogContext.get(LogContext.TRACE_ID));
            assertEquals("1234", LogContext.get(LogContext.SESSION_KEY));
            assertEquals("7", LogContext.get(LogContext.MSG_TYPE));
        } finally {
            LogContext.restore(previous);
        }
    }

    @Test
    public void traceIdsAreDistinctAcrossMessages() {
        Set<String> ids = new HashSet<String>();
        for (int i = 0; i < 1000; i++) {
            LogContext.Snapshot previous = LogContext.openTrace(1, 1);
            ids.add(LogContext.get(LogContext.TRACE_ID));
            LogContext.restore(previous);
        }
        assertEquals("1000 次 openTrace 必须给出 1000 个不同的 traceId（否则两条链路会被串成一条）",
                1000, ids.size());
    }

    /**
     * 核心用例：字段跨线程传播。我在这里验证"捕获发生在提交方、恢复发生在执行方"。
     * <p>
     * 我要求由 {@link LogContext#wrap} 在<b>提交方</b>完成捕获 —— 业务跑在 actor 的虚拟线程上，
     * 虚拟线程不继承线程局部变量（JEP 444）。
     */
    @Test
    public void wrapCarriesTheFieldsToAnotherThread() throws Exception {
        LogContext.Snapshot previous = LogContext.openTrace(4321, 9);
        try {
            final String expectedTraceId = LogContext.get(LogContext.TRACE_ID);
            final AtomicReference<String> seenTraceId = new AtomicReference<String>();
            final AtomicReference<String> seenSessionKey = new AtomicReference<String>();
            final CountDownLatch done = new CountDownLatch(1);

            Thread worker = new Thread(LogContext.wrap(new Runnable() {
                @Override
                public void run() {
                    seenTraceId.set(LogContext.get(LogContext.TRACE_ID));
                    seenSessionKey.set(LogContext.get(LogContext.SESSION_KEY));
                    done.countDown();
                }
            }), "log-context-probe");
            worker.start();

            assertTrue("工作线程未在超时内执行", done.await(10, TimeUnit.SECONDS));
            assertEquals("traceId 没有跨线程带过去", expectedTraceId, seenTraceId.get());
            assertEquals("sessionKey 没有跨线程带过去", "4321", seenSessionKey.get());
        } finally {
            LogContext.restore(previous);
        }
    }

    /**
     * 我要求工作线程自己的字段被还原 —— 否则线程复用会把"别人的字段"留在它身上。
     */
    @Test
    public void wrappedTaskRestoresWhatTheWorkerThreadHadBefore() throws Exception {
        final AtomicReference<String> during = new AtomicReference<String>();
        final AtomicReference<String> after = new AtomicReference<String>();
        final CountDownLatch done = new CountDownLatch(1);

        LogContext.Snapshot caller = LogContext.openTrace(600, 2);
        final Runnable captured;
        try {
            captured = LogContext.wrap(new Runnable() {
                @Override
                public void run() {
                    during.set(LogContext.get(LogContext.TRACE_ID));
                }
            });
        } finally {
            LogContext.restore(caller);
        }

        Thread worker = new Thread(new Runnable() {
            @Override
            public void run() {
                LogContext.Snapshot own = LogContext.put("workerField", "mine");
                try {
                    captured.run();
                } finally {
                    after.set(LogContext.get("workerField"));
                    LogContext.restore(own);
                    done.countDown();
                }
            }
        });
        worker.start();
        assertTrue("工作线程未在超时内执行", done.await(10, TimeUnit.SECONDS));

        assertNotNull("任务里应当看到捕获时的字段", during.get());
        assertEquals("工作线程自己的字段必须被还原（否则线程复用会串味）", "mine", after.get());
    }

    @Test
    public void wrappingInsideAWrappedTaskStillRestoresTheOuterContext() {
        LogContext.Snapshot outer = LogContext.openTrace(1, 1);
        try {
            final String outerTraceId = LogContext.get(LogContext.TRACE_ID);
            final AtomicReference<String> innerTraceId = new AtomicReference<String>();

            LogContext.wrap(new Runnable() {
                @Override
                public void run() {
                    LogContext.Snapshot inner = LogContext.openTrace(2, 2);
                    innerTraceId.set(LogContext.get(LogContext.TRACE_ID));
                    LogContext.restore(inner);
                    assertEquals("任务内部还原后要回到任务捕获的 traceId", outerTraceId,
                            LogContext.get(LogContext.TRACE_ID));
                }
            }).run();

            assertFalse("两次 openTrace 必须给出不同的 traceId", outerTraceId.equals(innerTraceId.get()));
            assertEquals("wrap 执行完必须回到外层的 traceId", outerTraceId, LogContext.get(LogContext.TRACE_ID));
        } finally {
            LogContext.restore(outer);
        }
    }

    /**
     * 我要求还原时把字段<b>清干净</b>：IO 线程是所有连接共用的，残留会把两个连接串成一条链路。
     */
    @Test
    public void restoreClearsTheFieldsWhenTheThreadHadNone() {
        LogContext.Snapshot previous = LogContext.openTrace(999, 3);
        assertNotNull(LogContext.get(LogContext.TRACE_ID));

        LogContext.restore(previous);

        assertNull("还原后不能留下 traceId", LogContext.get(LogContext.TRACE_ID));
        assertNull("还原后不能留下 sessionKey", LogContext.get(LogContext.SESSION_KEY));
        assertNull("还原后不能留下 msgType", LogContext.get(LogContext.MSG_TYPE));
    }

    @Test
    public void restoreDropsFieldsThatWereAddedAfterTheSnapshot() {
        LogContext.Snapshot empty = LogContext.snapshot();
        try {
            LogContext.put("kept", "1");
            LogContext.Snapshot withKept = LogContext.snapshot();
            LogContext.put("added", "2");
            assertEquals("2", LogContext.get("added"));

            LogContext.restore(withKept);

            assertEquals("快照里有的字段要保留", "1", LogContext.get("kept"));
            assertNull("快照之后新加的字段必须被清掉（否则会残留到下一个请求）", LogContext.get("added"));
        } finally {
            LogContext.restore(empty);
        }
    }

    /**
     * 定时器路径（空闲检测、延迟关闭）我要求只设会话键、但保住已有的 traceId。
     */
    @Test
    public void setSessionKeepsTheTraceIdAndReplacesOnlyTheSessionKey() {
        LogContext.Snapshot first = LogContext.openTrace(100, 4);
        try {
            String traceId = LogContext.get(LogContext.TRACE_ID);

            LogContext.Snapshot second = LogContext.setSession(200);
            try {
                assertEquals("200", LogContext.get(LogContext.SESSION_KEY));
                assertEquals("setSession 不应动 traceId", traceId, LogContext.get(LogContext.TRACE_ID));
            } finally {
                LogContext.restore(second);
            }

            assertEquals("100", LogContext.get(LogContext.SESSION_KEY));
        } finally {
            LogContext.restore(first);
        }
    }

    /**
     * 我要求扩展字段（{@code userId} / {@code roleId} 之类）也跟着契约字段一起跨线程走 ——
     * 否则业务在异步段打的日志又变回"查不出是谁"。
     */
    @Test
    public void extensionFieldsRideAlongWithTheContractFields() {
        LogContext.Snapshot previous = LogContext.put("userId", "u-42");
        try {
            final AtomicReference<String> seen = new AtomicReference<String>();
            LogContext.wrap(new Runnable() {
                @Override
                public void run() {
                    seen.set(LogContext.get("userId"));
                }
            }).run();
            assertEquals("扩展字段也要能跨线程带过去", "u-42", seen.get());
        } finally {
            LogContext.restore(previous);
        }
    }

    @Test
    public void putRejectsNullOrEmptyKeysAndNullValues() {
        try {
            LogContext.put(null, "x");
            fail("null 字段名必须被拒绝");
        } catch (IllegalArgumentException expected) {
            // 我要求非法入参在入口就暴露，不要留到日志收集端去猜
        }
        try {
            LogContext.put("", "x");
            fail("空串字段名必须被拒绝");
        } catch (IllegalArgumentException expected) {
            // 期望（我在这里断言抛的是 IllegalArgumentException，而不是静默忽略）
        }
        try {
            LogContext.put("k", null);
            fail("null 字段值必须被拒绝（要清空请用 restore 还原）");
        } catch (IllegalArgumentException expected) {
            // 我期望这里抛 IllegalArgumentException（见下一条断言的具体消息）
        }
    }

    /**
     * MDC 镜像的<b>一致性不变量</b>：我断言"探针说可用，MDC 里就真有值；说不可用，就不该有值"。
     * <p>
     * 我让这条在两种绑定下都成立 —— 它断言的是"探针没有说谎"，而不是"MDC 一定可用"。
     * 本模块用例的绑定是 {@code slf4j-simple}，实测它提供 {@code NOPMDCAdapter}
     * （{@code MDC.put} 不生效、{@code MDC.get} 恒为 null），所以走 else 分支；
     * 生产用 log4j2 / logback 时走 if 分支。
     * <p>
     * 这就是我不让 {@link LogContext} 把 MDC 当真相的原因：换绑定就静默失效，而用例测不出来。
     */
    @Test
    public void theMdcProbeTellsTheTruthAboutTheBinding() {
        LogContext.Snapshot previous = LogContext.openTrace(77, 8);
        try {
            String traceId = LogContext.get(LogContext.TRACE_ID);
            if (LogContext.isMdcMirrorUsable()) {
                assertEquals("探针说 MDC 可用，那 MDC 里就必须真有这个值",
                        traceId, MDC.get(LogContext.TRACE_ID));
            } else {
                assertNull("探针说 MDC 不可用时，MDC 里不该有值", MDC.get(LogContext.TRACE_ID));
            }
        } finally {
            LogContext.restore(previous);
            assertNull("探针不得把自己的键留在 MDC 里", MDC.get("logContextProbe"));
        }
    }
}