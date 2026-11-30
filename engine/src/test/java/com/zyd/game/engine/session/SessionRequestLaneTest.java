package com.zyd.game.engine.session;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Test;

/**
 * {@link SessionRequestLane} 的端到端用例（真实 actor runtime，不是用替身）。
 * <p>
 * 守住的是替代 {@code threadpool.MultiWorkers} 时立下的两条不变量：
 * <ol>
 *   <li><b>同一 sessionIdKey 严格串行且 FIFO</b> —— 这是旧实现
 *       {@code shardId % WorkerNum} 提供、也是业务代码一直依赖的前提
 *       （会话状态读写不需要加锁）；</li>
 *   <li><b>不同 sessionIdKey 之间并行</b> —— 否则改造会把并发度压回单线程。</li>
 * </ol>
 * <p>
 * 为什么不断言"额度等于 48"：额度来自 {@code actor_runtime.xml}，是运维参数；
 * 把它写死进用例会让"调额度"变成"改测试"。这里只断言语义（串行/并行），不断言数值。
 * <p>
 * 注意：用例<b>刻意不调用</b> {@code ActorRuntimeControl.shutdownGracefully()} ——
 * 那会把进程级 runtime 永久关掉，导致同一 JVM 里后续用例全部失败。
 */
public class SessionRequestLaneTest {

    /**
     * 本用例专用的会话 id，避免与其它用例互相干扰（同一个 id 会共享同一个邮箱）。
     */
    private static final int SERIAL_SESSION_ID_KEY = 4242;

    @Test
    public void sameSessionKeyExecutesSeriallyAndInFifoOrder() throws Exception {
        final int count = 200;
        final AtomicInteger running = new AtomicInteger();
        final AtomicInteger maxConcurrent = new AtomicInteger();
        final List<Integer> executed = Collections.synchronizedList(new ArrayList<Integer>());
        final CountDownLatch done = new CountDownLatch(count);

        for (int i = 0; i < count; i++) {
            final int seq = i;
            SessionRequestLane.submitCritical(SERIAL_SESSION_ID_KEY, () -> {
                maxConcurrent.accumulateAndGet(running.incrementAndGet(), Math::max);
                executed.add(seq);
                running.decrementAndGet();
                done.countDown();
            });
        }

        assertTrue("lane 未在超时内排空", done.await(30, TimeUnit.SECONDS));
        assertEquals("同一 sessionIdKey 必须一次只执行一条消息", 1, maxConcurrent.get());
        assertEquals(count, executed.size());
        for (int i = 0; i < count; i++) {
            assertEquals("同一 sessionIdKey 的消息必须保持 FIFO 顺序", Integer.valueOf(i), executed.get(i));
        }
    }

    @Test
    public void differentSessionKeysRunInParallel() throws Exception {
        final int keys = 8;
        final long sleepMs = 200L;
        final CountDownLatch done = new CountDownLatch(keys);

        long beginNS = System.nanoTime();
        for (int k = 0; k < keys; k++) {
            SessionRequestLane.submitCritical(90_000 + k, () -> {
                try {
                    Thread.sleep(sleepMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                done.countDown();
            });
        }
        assertTrue("lane 未在超时内排空", done.await(30, TimeUnit.SECONDS));
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - beginNS);

        long serializedWouldBeMs = keys * sleepMs;
        assertTrue("不同 sessionIdKey 不应被串行化：elapsedMs=" + elapsedMs
                        + "（串行会是 " + serializedWouldBeMs + "ms）",
                elapsedMs < serializedWouldBeMs / 2);
    }
}
