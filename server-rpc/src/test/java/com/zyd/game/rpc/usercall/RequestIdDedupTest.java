package com.zyd.game.rpc.usercall;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Test;

/**
 * {@link RequestIdDedup} 的语义：<b>同一 id 只执行一次；重试拿到第一次的结论；窗口是容量 64 的 FIFO</b>。
 *
 * <h2>为什么值得一条用例</h2>
 * 去重的失效形态是「同一个人被踢两次」而两边日志都显示成功 —— 没有报错、没有异常，
 * 只能靠用例钉住。反过来「只记见过」会把「第一次不在线」的重试变成 {@code DUPLICATE}，
 * 调用方据此报成功，人却还在线。所以两条边界都要钉：
 * ① 执行中 vs 已完成必须可区分；② 被淘汰的 id 再出现会被当成第一次。
 *
 * <h2>敏感性（1:1）</h2>
 * 把 {@code tryBegin} 改成永远返回 {@code true} → {@link #firstClaimWinsAndSecondIsRejected()} 红；
 * 去掉容量淘汰 → {@link #capacityEvictsTheOldest()} 红（表无限增长，且被淘汰断言不成立）；
 * 让 {@code complete} 不记录结论 → {@link #completedOutcomeIsReplayed()} 红。
 */
public class RequestIdDedupTest {

    @Test
    public void firstClaimWinsAndSecondIsRejected() {
        RequestIdDedup dedup = new RequestIdDedup();

        assertTrue("第一次见：应执行", dedup.tryBegin("req-1"));
        assertFalse("同一 id 再来：不能执行第二次", dedup.tryBegin("req-1"));
        assertEquals(1, dedup.size());
    }

    @Test
    public void inProgressHasNoOutcome() {
        RequestIdDedup dedup = new RequestIdDedup();

        assertTrue(dedup.tryBegin("req-1"));

        assertEquals("还在执行中 = 没有结论（调用方不能把它当成功）", null, dedup.completedOutcome("req-1"));
        assertEquals("没见过的 id 也没有结论", null, dedup.completedOutcome("req-404"));
    }

    @Test
    public void completedOutcomeIsReplayed() {
        RequestIdDedup dedup = new RequestIdDedup();

        assertTrue(dedup.tryBegin("req-1"));
        dedup.complete("req-1", "USER_OFFLINE");

        assertFalse("已完成也不能再执行", dedup.tryBegin("req-1"));
        assertEquals("重试必须拿到第一次的结论，而不是笼统的重复",
                "USER_OFFLINE", dedup.completedOutcome("req-1"));
    }

    @Test
    public void differentIdsAreIndependent() {
        RequestIdDedup dedup = new RequestIdDedup();

        assertTrue(dedup.tryBegin("a"));
        assertTrue(dedup.tryBegin("b"));
        assertEquals(2, dedup.size());
    }

    @Test
    public void capacityEvictsTheOldest() {
        RequestIdDedup dedup = new RequestIdDedup(2);

        assertTrue(dedup.tryBegin("a"));
        dedup.complete("a", "OK");
        assertTrue(dedup.tryBegin("b"));
        assertTrue("满了淘汰最旧的（a）", dedup.tryBegin("c"));
        assertEquals(2, dedup.size());
        assertFalse("b 还在窗口里", dedup.tryBegin("b"));
        assertTrue("a 已被淘汰：再出现会被当成第一次（重试窗口不能长到夹 64 个新请求）",
                dedup.tryBegin("a"));
        assertEquals("结论随淘汰一起消失（这正是窗口的代价）", null, dedup.completedOutcome("a"));
    }

    @Test
    public void blankRequestIdIsRejected() {
        RequestIdDedup dedup = new RequestIdDedup();
        for (String blank : new String[] {null, "", "   "}) {
            try {
                dedup.tryBegin(blank);
                fail("空幂等键无法去重，必须拒绝（静默当成第一次会让重试重复执行）");
            } catch (IllegalArgumentException expected) {
                assertTrue(expected.getMessage().contains("requestId"));
            }
        }
    }

    @Test
    public void blankOutcomeIsRejected() {
        RequestIdDedup dedup = new RequestIdDedup();
        assertTrue(dedup.tryBegin("req-1"));
        for (String blank : new String[] {null, "", "   "}) {
            try {
                dedup.complete("req-1", blank);
                fail("没有结论就不能标记完成（否则重试拿到空原因）");
            } catch (IllegalArgumentException expected) {
                assertTrue(expected.getMessage().contains("结论"));
            }
        }
        assertEquals("拒绝空结论后仍是执行中", null, dedup.completedOutcome("req-1"));
    }

    @Test
    public void invalidCapacityIsRejected() {
        try {
            new RequestIdDedup(0);
            fail("容量必须为正");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("容量"));
        }
    }

    /** 并发同 id：只能有一个线程拿到「第一次」。 */
    @Test
    public void concurrentSameIdOnlyOneWins() throws Exception {
        RequestIdDedup dedup = new RequestIdDedup();
        int threads = 8;
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        AtomicInteger firsts = new AtomicInteger();
        for (int i = 0; i < threads; i++) {
            new Thread(() -> {
                try {
                    start.await();
                    if (dedup.tryBegin("same-id")) {
                        firsts.incrementAndGet();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            }, "dedup-" + i).start();
        }
        start.countDown();
        assertTrue("并发线程必须在 5s 内结束", done.await(5, java.util.concurrent.TimeUnit.SECONDS));

        assertEquals("同一个 id 只能有一次「第一次」", 1, firsts.get());
    }
}
