package com.zyd.game.engine.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Test;

/**
 * {@link CopyAndClearList} 的并发契约用例。
 * <p>
 * 守的是"复制 + 清空是一个原子步骤"这条不变量 —— 它一旦被破坏，表现是
 * <b>静默丢任务</b>或<b>重复关闭会话</b>，都不报错、只在压力下偶发，
 * 所以必须有一条确定性的用例把它钉住。
 * <p>
 * 注意：本用例<b>不</b>触碰 actor runtime，也不依赖 {@code -Dcom.zyd.game.actor.observe}，
 * 可以在 surefire 里裸跑。
 */
public class CopyAndClearListTest {

	/** 生产者线程数 */
	private static final int PRODUCER_THREADS = 4;
	/** 每个生产者写入的元素数 */
	private static final int ITEMS_PER_PRODUCER = 20_000;

	/**
	 * 并发生产者 + 反复取批次：所有元素必须<b>恰好</b>被取走一次 —— 不丢、不重。
	 * <p>
	 * 这条用例能发现两类缺陷：
	 * <ul>
	 *   <li>把"复制"和"清空"拆成两个临界区 → 中间进入的元素既没被复制又被清掉（丢失）；</li>
	 *   <li>先清空后复制（或复制时未持锁）→ 同一元素出现在两个批次里（重复）。</li>
	 * </ul>
	 */
	@Test
	public void copyAndClearIsAtomicUnderConcurrentProducers() throws Exception {
		final CopyAndClearList<Integer> list = new CopyAndClearList<>(16, 4096);
		final CountDownLatch startGate = new CountDownLatch(1);
		final AtomicBoolean producersDone = new AtomicBoolean(false);
		final AtomicInteger startedProducers = new AtomicInteger(0);

		List<Thread> producers = new ArrayList<Thread>();
		for (int p = 0; p < PRODUCER_THREADS; p++) {
			final int producerId = p;
			Thread t = new Thread(new Runnable() {
				@Override
				public void run() {
					startedProducers.incrementAndGet();
					try {
						startGate.await();
					} catch (InterruptedException ie) {
						Thread.currentThread().interrupt();
						return;
					}
					for (int i = 0; i < ITEMS_PER_PRODUCER; i++) {
						// 各生产者的取值区间互不重叠，便于用 Set 判定"不重"
						list.add(producerId * ITEMS_PER_PRODUCER + i);
					}
				}
			}, "producer-" + p);
			t.setDaemon(true);
			producers.add(t);
			t.start();
		}
		// 等生产者真正就绪再放行，避免"先启动的先跑完"削弱并发度
		long readyDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
		while (startedProducers.get() < PRODUCER_THREADS && System.nanoTime() < readyDeadline) {
			Thread.yield();
		}
		assertEquals("生产者线程未全部就绪", PRODUCER_THREADS, startedProducers.get());
		startGate.countDown();

		final int expectedTotal = PRODUCER_THREADS * ITEMS_PER_PRODUCER;
		Set<Integer> seen = new HashSet<Integer>();
		int duplicateCount = 0;
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);

		while (true) {
			List<Integer> batch = list.getCopyListAndClear();
			for (Integer v : batch) {
				if (!seen.add(v)) {
					duplicateCount++;
				}
			}
			boolean allProducersFinished = true;
			for (Thread t : producers) {
				if (t.isAlive()) {
					allProducersFinished = false;
					break;
				}
			}
			if (allProducersFinished) {
				producersDone.set(true);
				// 生产者全部退出后不再有写入，此时 size()==0 即表示已排空
				if (list.size() == 0) {
					break;
				}
			}
			if (System.nanoTime() > deadline) {
				fail("60s 内未能排空：collected=" + seen.size() + "/" + expectedTotal
						+ "，说明批次既没被取走也没被清空");
			}
		}

		assertTrue("生产者未在期限内结束", producersDone.get());
		assertEquals("批次里出现了重复元素：复制与清空不是原子的", 0, duplicateCount);
		assertEquals("元素丢失：批次没有覆盖全部写入", expectedTotal, seen.size());
		assertEquals("排空后 size 应为 0", 0, list.size());
	}

	/**
	 * 空批次必须是<b>不可变</b>的。
	 * <p>
	 * 回归目标：过去无元素时返回的是内部字段 {@code EMPTY_LIST}（一个共享的可变空列表），
	 * 调用方往里 {@code add} 会让该元素"凭空"出现在后续每一次空批次里。
	 * 现在应立刻抛 {@link UnsupportedOperationException}，而不是静默污染。
	 */
	@Test
	public void emptyBatchIsImmutable() {
		CopyAndClearList<String> list = new CopyAndClearList<String>(4, 8);

		List<String> empty = list.getCopyListAndClear();
		assertTrue("无元素时应返回空列表", empty.isEmpty());

		try {
			empty.add("污染");
			fail("空批次必须不可变：可变空列表会被调用方改坏，进而污染后续所有空批次");
		} catch (UnsupportedOperationException expected) {
			// 预期
		}

		// 再次取仍是空的，证明上一步没有污染内部状态
		assertTrue(list.getCopyListAndClear().isEmpty());
	}

	/** size / 取批次 / 缩容 的基本契约，并验证返回的副本与内部状态解耦。 */
	@Test
	public void batchIsPrivateCopyAndSizeTracksPending() {
		CopyAndClearList<Integer> list = new CopyAndClearList<Integer>(4, 8);
		assertEquals(0, list.size());

		list.add(1);
		list.addAll(Arrays.asList(2, 3));
		assertEquals(3, list.size());

		List<Integer> batch = list.getCopyListAndClear();
		assertEquals(Arrays.asList(1, 2, 3), batch);
		assertEquals("取走批次后应清空", 0, list.size());

		// 副本归调用方所有：改它不能影响内部状态
		batch.add(99);
		assertTrue("内部状态被返回的列表影响了", list.getCopyListAndClear().isEmpty());

		// 越过 shrinkSize 触发缩容后，本对象必须仍可正常使用
		CopyAndClearList<Integer> shrinkable = new CopyAndClearList<Integer>(2, 4);
		for (int i = 0; i < 10; i++) {
			shrinkable.add(i);
		}
		assertEquals(10, shrinkable.size());
		assertEquals("缩容不应丢元素", 10, shrinkable.getCopyListAndClear().size());
		assertEquals(0, shrinkable.size());
		shrinkable.add(7);
		assertEquals("缩容后仍可继续使用", 1, shrinkable.size());
		assertEquals(Arrays.asList(7), shrinkable.getCopyListAndClear());
	}
}
