package com.zyd.game.gameserver.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Test;

/**
 * {@link CopyAndClearList} 的语义守卫：<b>取走即清空、且不丢不重</b>。
 *
 * <h2>为什么这几条值得测</h2>
 * 它服务的是批量写库（日志表）。三类缺陷都<b>不会报错</b>：
 * <ul>
 *   <li>「取走时没有真正清空」→ 同一批参数被写两次（重复行，只能靠对账发现）；</li>
 *   <li>「先复制再清空不是原子的」→ 两步之间进来的行被清掉却没进任何一批（丢行）；</li>
 *   <li>「空的时候返回可变的共享列表」→ 某处 {@code add} 会污染所有调用方的「空」。</li>
 * </ul>
 *
 * <h2>敏感性（1:1）</h2>
 * 把 {@link CopyAndClearList#getCopyListAndClear()} 里的 {@code clearLocked()} 删掉 →
 * {@link #copyAndClearLeavesNothingBehind()} 与 {@link #concurrentAddAndDrainLoseNothing()} 红。
 */
public class CopyAndClearListTest {

    @Test
    public void copyAndClearLeavesNothingBehind() {
        CopyAndClearList<String> buffer = new CopyAndClearList<String>(4, 1000);
        buffer.add("a");
        buffer.add("b");

        List<String> taken = buffer.getCopyListAndClear();

        assertEquals("取走的必须是当前这一批", Arrays.asList("a", "b"), taken);
        assertEquals("取走之后缓冲区必须为空", 0, buffer.size());
        assertTrue("第二次取走必须是空", buffer.getCopyListAndClear().isEmpty());
    }

    @Test
    public void emptyResultIsSharedAndImmutable() {
        CopyAndClearList<String> buffer = new CopyAndClearList<String>(4, 1000);

        List<String> first = buffer.getCopyListAndClear();
        List<String> second = buffer.getCopyListAndClear();

        assertTrue("空的时候返回空列表", first.isEmpty());
        assertSame("空时返回共享实例（省掉每次 flush 一个 ArrayList 的分配）", first, second);
        try {
            first.add("polluted");
            fail("返回的空列表必须是不可变的：允许修改会让所有调用方共享脏数据");
        } catch (UnsupportedOperationException expected) {
            // 预期
        }
    }

    @Test
    public void nonEmptyResultIsAnIndependentCopy() {
        CopyAndClearList<String> buffer = new CopyAndClearList<String>(4, 1000);
        buffer.add("a");

        List<String> taken = buffer.getCopyListAndClear();
        taken.add("later");

        buffer.add("b");
        assertEquals("取走的副本必须与缓冲区脱钩（否则写库线程的排序会改到别人手里那一批）",
                1, buffer.size());
    }

    @Test
    public void addAllIgnoresNullAndEmpty() {
        CopyAndClearList<String> buffer = new CopyAndClearList<String>(4, 1000);

        buffer.addAll(null);
        buffer.addAll(new ArrayList<String>());

        assertEquals("null / 空集合不是错误，只是没有东西可加", 0, buffer.size());
    }

    @Test
    public void shrinkKeepsContentsUsable() {
        CopyAndClearList<String> buffer = new CopyAndClearList<String>(2, 2);
        buffer.add("a");
        buffer.add("b");

        assertEquals("达到 shrinkSize 时收缩底层数组，但内容必须原样交出",
                Arrays.asList("a", "b"), buffer.getCopyListAndClear());
        assertEquals(0, buffer.size());

        buffer.add("c");
        assertEquals("收缩之后仍可继续使用", 1, buffer.size());
    }

    /**
     * 并发：N 个写线程各投 M 行，同时有读者反复取走 —— <b>总数必须守恒</b>。
     *
     * <p>这是「复制 + 清空必须是原子动作」的直接判据：非原子实现会丢行或重复行。
     */
    @Test
    public void concurrentAddAndDrainLoseNothing() throws Exception {
        final int writers = 4;
        final int perWriter = 2000;
        final CopyAndClearList<Integer> buffer = new CopyAndClearList<Integer>(64, 100000);
        final AtomicInteger drained = new AtomicInteger();
        final CountDownLatch start = new CountDownLatch(1);
        final int total = writers * perWriter;

        Thread drainer = new Thread(() -> {
            try {
                start.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            while (drained.get() < total) {
                drained.addAndGet(buffer.getCopyListAndClear().size());
            }
        }, "drainer");
        drainer.start();

        List<Thread> threads = new ArrayList<Thread>();
        for (int w = 0; w < writers; w++) {
            final int base = w * perWriter;
            Thread t = new Thread(() -> {
                try {
                    start.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                for (int i = 0; i < perWriter; i++) {
                    buffer.add(Integer.valueOf(base + i));
                }
            }, "writer-" + w);
            threads.add(t);
            t.start();
        }

        start.countDown();
        for (Thread t : threads) {
            t.join(30000);
        }
        // 写完之后把剩下的取干净（drainer 可能刚好在总数达成时退出）
        drained.addAndGet(buffer.getCopyListAndClear().size());
        drainer.join(30000);

        assertEquals("并发投递 + 并发取走，总数必须恰好守恒（丢行 / 重复行都不允许）",
                total, drained.get());
    }
}
