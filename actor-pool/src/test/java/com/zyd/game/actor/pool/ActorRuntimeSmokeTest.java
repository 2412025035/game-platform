package com.zyd.game.actor.pool;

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
 * actor 运行时的端到端语义用例。我用真实 runtime 而不是用替身：串行与并行只有真跑才看得出来。
 * <p>
 * 守的是这个框架对上层承诺的<b>两条核心不变量</b>：
 * <ol>
 *   <li><b>同一个 key 内严格串行且 FIFO</b> —— 上层业务正是靠它才敢在消息体里
 *       直接读写自己的状态而不加锁；这条一旦破了，业务侧的并发缺陷会到处冒出来，
 *       而且表现为"偶发数据错乱"，极难定位；</li>
 *   <li><b>不同 key 之间并行</b> —— 否则整个框架退化成单线程，
 *       表现为"功能都对、吞吐上不去"。</li>
 * </ol>
 * <p>
 * 为什么不断言具体额度数值：额度是可调参数（配置或代码里给），
 * 把它写死进用例会让"调参数"变成"改用例"。这里只断言语义。
 * <p>
 * <b>不要</b>在本用例里调用 {@link ActorRuntimeControl#shutdownGracefully()} ——
 * 那会把<b>进程级</b> runtime 永久关掉，导致同一 JVM 里后续用例全部失败。
 */
public class ActorRuntimeSmokeTest {

	/** 同 key 串行用例的消息条数。我取一个小数字就够：要验的是"顺序"，不是吞吐。 */
	private static final int SERIAL_MESSAGE_COUNT = 200;
	/** 跨 key 并行用例的 key 数与每条消息耗时。我让每条消息睡一下，好让"并行"在时间上看得出来。 */
	private static final int PARALLEL_KEY_COUNT = 8;
	private static final long PARALLEL_SLEEP_MS = 200L;
	/** 等待上限。我给足余量（真实调度有抖动），但不至于让用例挂死。 */
	private static final long WAIT_SECONDS = 30L;

	/**
	 * 用例专用的模块入口。我在这里注册一个独立模块名，避免与其它用例的额度互相影响。
	 * <p>
	 * 额度在构造器里<b>写死</b>（而不是走 {@code MODULE_PERMIT_FROM_CONFIG}）：
	 * 本用例断言的是语义，不该被 {@code actor_runtime.xml} 的调参影响。
	 */
	private static final class TestLane extends ModuleActorEntry {

		private static final String MODULE = "actor_test_lane";
		private static final TestLane INSTANCE = new TestLane();

		private TestLane() {
			super(MODULE, 8);
		}

		static void submitCritical(long subjectId, Runnable action) {
			INSTANCE.submitCritical(ActorKey.of(MODULE, "subject", subjectId), action);
		}
	}

	@Test
	public void sameKeyRunsSeriallyAndInFifoOrder() throws Exception {
		final AtomicInteger running = new AtomicInteger();
		final AtomicInteger maxConcurrent = new AtomicInteger();
		final List<Integer> executed = Collections.synchronizedList(new ArrayList<Integer>());
		final CountDownLatch done = new CountDownLatch(SERIAL_MESSAGE_COUNT);

		for (int i = 0; i < SERIAL_MESSAGE_COUNT; i++) {
			final int seq = i;
			TestLane.submitCritical(7001L, new Runnable() {
				@Override
				public void run() {
					maxConcurrent.accumulateAndGet(running.incrementAndGet(), Math::max);
					executed.add(seq);
					running.decrementAndGet();
					done.countDown();
				}
			});
		}

		assertTrue("runtime 未在超时内排空", done.await(WAIT_SECONDS, TimeUnit.SECONDS));
		assertEquals("同一个 key 必须一次只执行一条消息（串行）", 1, maxConcurrent.get());
		assertEquals(SERIAL_MESSAGE_COUNT, executed.size());
		for (int i = 0; i < SERIAL_MESSAGE_COUNT; i++) {
			assertEquals("同一个 key 的消息必须保持 FIFO 顺序", Integer.valueOf(i), executed.get(i));
		}
	}

	@Test
	public void differentKeysRunInParallel() throws Exception {
		final CountDownLatch done = new CountDownLatch(PARALLEL_KEY_COUNT);

		long beginNS = System.nanoTime();
		for (int k = 0; k < PARALLEL_KEY_COUNT; k++) {
			TestLane.submitCritical(8001L + k, new Runnable() {
				@Override
				public void run() {
					try {
						Thread.sleep(PARALLEL_SLEEP_MS);
					} catch (InterruptedException e) {
						Thread.currentThread().interrupt();
					}
					done.countDown();
				}
			});
		}
		assertTrue("runtime 未在超时内排空", done.await(WAIT_SECONDS, TimeUnit.SECONDS));
		long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - beginNS);

		long serializedWouldBeMs = PARALLEL_KEY_COUNT * PARALLEL_SLEEP_MS;
		assertTrue("不同 key 不应被串行化：elapsedMs=" + elapsedMs
						+ "（串行会是 " + serializedWouldBeMs + "ms）",
				elapsedMs < serializedWouldBeMs / 2);
	}
}