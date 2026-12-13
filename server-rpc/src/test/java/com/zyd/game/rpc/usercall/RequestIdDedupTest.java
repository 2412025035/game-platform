package com.zyd.game.rpc.usercall;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Test;

/**
 * {@link RequestIdDedup} 的语义：<b>同一 id、同一内容只执行一次；重试拿到第一次的结论；
 * 同一 id 不同内容明确拒绝；窗口是容量 64 的 FIFO</b>。
 *
 * <h2>为什么值得一条用例</h2>
 * 去重的失效形态是「同一个人被踢两次」而两边日志都显示成功 —— 没有报错、没有异常，
 * 只能靠用例钉住。反过来「只记见过」会把「第一次不在线」的重试变成 {@code DUPLICATE}，
 * 调用方据此报成功，人却还在线。所以三条边界都要钉：
 * ① 执行中 vs 已完成必须可区分；② 被淘汰的 id 再出现会被当成第一次；
 * ③ 同一 id 换了内容不能被当成重试（否则第一次的结论会被回给另一个请求）。
 *
 * <h2>敏感性（1:1）</h2>
 * 把 {@code begin} 改成永远返回 {@code EXECUTE} → {@link #firstClaimWinsAndSecondIsRejected()} 红；
 * 去掉容量淘汰 → {@link #capacityEvictsTheOldest()} 红（表无限增长，且被淘汰断言不成立）；
 * 让 {@code complete} 不记录结论 → {@link #completedOutcomeIsReplayed()} 红；
 * 去掉指纹比对（内容不同也当重试）→ {@link #sameIdWithDifferentContentIsRejectedWhileInProgress()} 与
 * {@link #sameIdWithDifferentContentIsNotReplayedAfterCompletion()} 红。
 */
public class RequestIdDedupTest {

    private static final String FP = "1001|提示";

    private static final String OTHER_FP = "2002|提示";

    @Test
    public void firstClaimWinsAndSecondIsRejected() {
        RequestIdDedup dedup = new RequestIdDedup();

        assertEquals("第一次见：应执行", RequestIdDedup.Verdict.EXECUTE,
                dedup.begin("req-1", FP).verdict());
        assertEquals("同一 id、同一内容再来：不能执行第二次", RequestIdDedup.Verdict.IN_PROGRESS,
                dedup.begin("req-1", FP).verdict());
        assertEquals(1, dedup.size());
    }

    @Test
    public void inProgressHasNoOutcome() {
        RequestIdDedup dedup = new RequestIdDedup();

        assertTrue(dedup.begin("req-1", FP).verdict() == RequestIdDedup.Verdict.EXECUTE);

        assertEquals("还在执行中 = 没有结论（调用方不能把它当成功）", RequestIdDedup.Verdict.IN_PROGRESS,
                dedup.begin("req-1", FP).verdict());
        assertEquals("没见过的 id 是第一次", RequestIdDedup.Verdict.EXECUTE,
                dedup.begin("req-404", FP).verdict());
    }

    @Test
    public void completedOutcomeIsReplayed() {
        RequestIdDedup dedup = new RequestIdDedup();

        dedup.begin("req-1", FP);
        dedup.complete("req-1", FP, "USER_OFFLINE");

        RequestIdDedup.Attempt retry = dedup.begin("req-1", FP);
        assertEquals("已完成也不能再执行", RequestIdDedup.Verdict.REPLAY, retry.verdict());
        assertEquals("重试必须拿到第一次的结论，而不是笼统的重复", "USER_OFFLINE", retry.outcome());
    }

    @Test
    public void sameIdWithDifferentContentIsRejectedWhileInProgress() {
        RequestIdDedup dedup = new RequestIdDedup();
        dedup.begin("req-1", FP);

        RequestIdDedup.Attempt other = dedup.begin("req-1", OTHER_FP);

        assertEquals("同一个 id 换了内容：不是重试，不能执行", RequestIdDedup.Verdict.CONFLICT,
                other.verdict());
        assertNull("冲突时没有可重放的结论", other.outcome());
        assertEquals("冲突不占位、不改变原记录", 1, dedup.size());
    }

    @Test
    public void sameIdWithDifferentContentIsNotReplayedAfterCompletion() {
        RequestIdDedup dedup = new RequestIdDedup();
        dedup.begin("req-1", FP);
        dedup.complete("req-1", FP, "USER_OFFLINE");

        RequestIdDedup.Attempt other = dedup.begin("req-1", OTHER_FP);

        assertEquals("把第一次的结论回给另一个请求，等于说「用户 B 不在线」而 B 根本没被处理",
                RequestIdDedup.Verdict.CONFLICT, other.verdict());
        assertNull(other.outcome());
    }

    @Test
    public void differentIdsAreIndependent() {
        RequestIdDedup dedup = new RequestIdDedup();

        assertEquals(RequestIdDedup.Verdict.EXECUTE, dedup.begin("a", FP).verdict());
        assertEquals(RequestIdDedup.Verdict.EXECUTE, dedup.begin("b", FP).verdict());
        assertEquals(2, dedup.size());
    }

    @Test
    public void capacityEvictsTheOldest() {
        RequestIdDedup dedup = new RequestIdDedup(2);

        dedup.begin("a", FP);
        dedup.complete("a", FP, "OK");
        dedup.begin("b", FP);
        assertEquals("满了淘汰最旧的（a）", RequestIdDedup.Verdict.EXECUTE, dedup.begin("c", FP).verdict());
        assertEquals(2, dedup.size());
        assertEquals("b 还在窗口里", RequestIdDedup.Verdict.IN_PROGRESS, dedup.begin("b", FP).verdict());
        assertEquals("淘汰要计数（它增长说明重试窗口正在被挤占）", 1, dedup.evictions());
        assertEquals("a 已被淘汰：再出现会被当成第一次（重试窗口不能长到夹 64 个新请求）",
                RequestIdDedup.Verdict.EXECUTE, dedup.begin("a", FP).verdict());
        assertEquals("a 重新占位又挤掉了一条（b），所以累计是 2", 2, dedup.evictions());
    }

    @Test
    public void outcomeIsKeptEvenIfThePlaceholderWasEvicted() {
        RequestIdDedup dedup = new RequestIdDedup(1);

        dedup.begin("a", FP);
        assertEquals("b 进来时把仍在执行的 a 挤掉", RequestIdDedup.Verdict.EXECUTE,
                dedup.begin("b", OTHER_FP).verdict());
        dedup.complete("a", FP, "OK");

        assertEquals("执行完却记不上会变成未知状态：被淘汰后仍写回", RequestIdDedup.Verdict.REPLAY,
                dedup.begin("a", FP).verdict());
    }

    @Test
    public void blankRequestIdIsRejected() {
        RequestIdDedup dedup = new RequestIdDedup();
        for (String blank : new String[] {null, "", "   "}) {
            try {
                dedup.begin(blank, FP);
                fail("空幂等键无法去重，必须拒绝（静默当成第一次会让重试重复执行）");
            } catch (IllegalArgumentException expected) {
                assertTrue(expected.getMessage().contains("requestId"));
            }
        }
    }

    @Test
    public void blankFingerprintIsRejected() {
        RequestIdDedup dedup = new RequestIdDedup();
        for (String blank : new String[] {null, "", "   "}) {
            try {
                dedup.begin("req-1", blank);
                fail("没有内容指纹就无法区分重试与同键不同内容，必须拒绝");
            } catch (IllegalArgumentException expected) {
                assertTrue(expected.getMessage().contains("指纹"));
            }
        }
    }

    @Test
    public void blankOutcomeIsRejected() {
        RequestIdDedup dedup = new RequestIdDedup();
        dedup.begin("req-1", FP);
        for (String blank : new String[] {null, "", "   "}) {
            try {
                dedup.complete("req-1", FP, blank);
                fail("没有结论就不能标记完成（否则重试拿到空原因）");
            } catch (IllegalArgumentException expected) {
                assertTrue(expected.getMessage().contains("结论"));
            }
        }
        assertEquals("拒绝空结论后仍是执行中", RequestIdDedup.Verdict.IN_PROGRESS,
                dedup.begin("req-1", FP).verdict());
    }

    @Test
    public void outcomeCannotBeRecordedForDifferentContent() {
        RequestIdDedup dedup = new RequestIdDedup();
        dedup.begin("req-1", FP);
        try {
            dedup.complete("req-1", OTHER_FP, "OK");
            fail("结论要记给内容相同的那次占位");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("requestId"));
        }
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

    /** 并发同 id、同内容：只能有一个线程拿到「第一次」。 */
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
                    if (dedup.begin("same-id", FP).verdict() == RequestIdDedup.Verdict.EXECUTE) {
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
        assertFalse("其余线程拿到的都不是「执行」", firsts.get() > 1);
    }
}
