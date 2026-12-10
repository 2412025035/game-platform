package com.zyd.game.engine.session;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * {@link ProcessInflateBudget} 的判据（2026-12-10）：<b>进程级总量</b>必须挡住"多连接合力放大"。
 *
 * <h2>它守的洞（实测数字）</h2>
 * 单会话预算是 8 MB/秒，但 inflate 约 1 GB/s —— 开 <b>125 个连接</b>就能打满一个核对。
 * 进程预算 64 MB/秒把这个上限钉在单核 6.4%。
 *
 * <p><b>1:1 敏感性验证</b>：把 {@code tryAcquire} 的 {@code used <= bytesPerSecond} 改成
 * {@code true}（即"永不拒绝"）→ {@link #rejectsBeyondTheProcessBudget()} 失败；
 * 把窗口重置那段删掉 → {@link #windowResetsAfterOneSecond()} 失败。
 *
 * <p><b>为什么每个用例都要 {@link ProcessInflateBudget#reset()}</b>：静态状态跨用例共享，
 * 上一个用例把额度吃光会让下一个用例莫名被拒 —— 那种失败看起来像逻辑错。
 *
 * <p>并发约定：单线程用例；{@code tryAcquire} 本身是原子的。
 */
public class ProcessInflateBudgetTest {

    @Before
    public void clearBudget() {
        ProcessInflateBudget.reset();
    }

    @After
    public void restoreBudget() {
        ProcessInflateBudget.reset();
    }

    @Test
    public void defaultBudgetMatchesTheDocumentedNumber() {
        assertEquals("默认额度必须是类注释里那个数（改动时要同时更新注释与文档）",
                64 * 1024 * 1024, ProcessInflateBudget.DEFAULT_BYTES_PER_SECOND);
        assertEquals(ProcessInflateBudget.DEFAULT_BYTES_PER_SECOND, ProcessInflateBudget.bytesPerSecond());
    }

    @Test
    public void rejectsBeyondTheProcessBudget() {
        ProcessInflateBudget.overrideBytesPerSecondForTest(1000);
        assertTrue("100 字节必须放行", ProcessInflateBudget.tryAcquire(100));
        assertTrue("再 800 字节（累计 900）必须放行", ProcessInflateBudget.tryAcquire(800));
        assertTrue("刚好到 1000 必须放行（判据是 <=）", ProcessInflateBudget.tryAcquire(100));
        assertFalse("超过 1000 必须拒绝", ProcessInflateBudget.tryAcquire(1));
        assertEquals("被拒的字节也要计入（它是上限而不是计费，多算不会放过更多）",
                1001, ProcessInflateBudget.bytesInCurrentWindow());
    }

    @Test
    public void windowResetsAfterOneSecond() throws Exception {
        ProcessInflateBudget.overrideBytesPerSecondForTest(1000);
        assertTrue(ProcessInflateBudget.tryAcquire(1000));
        assertFalse("本窗口已满", ProcessInflateBudget.tryAcquire(1));

        Thread.sleep(1100L);
        assertTrue("跨过 1 秒后额度必须重置（否则一次突发会让之后永久被拒）",
                ProcessInflateBudget.tryAcquire(1000));
    }

    @Test
    public void manySessionsCannotExceedTheProcessCap() {
        // 模拟 200 个会话各申请 1 MB（单会话额度都够，合计 200 MB > 64 MB）
        ProcessInflateBudget.overrideBytesPerSecondForTest(64 * 1024 * 1024);
        int granted = 0;
        for (int i = 0; i < 200; i++) {
            if (ProcessInflateBudget.tryAcquire(1024 * 1024)) {
                granted++;
            }
        }
        assertEquals("最多只能放行 64 个 1 MB（= 64 MB 上限），实际=" + granted, 64, granted);
        // 【口径】bytesInCurrentWindow 是"本窗口的申请总量"，包含被拒的那些 ——
        // 所以它是 200 MB 而不是 64 MB。这个语义必须写清楚，否则拿它当"实际解压了多少"会看错。
        assertEquals("申请总量含被拒的部分", 200L * 1024 * 1024, ProcessInflateBudget.bytesInCurrentWindow());
        assertTrue("但真正放行（会去 inflate）的量不超过上限", granted * 1024L * 1024 <= 64L * 1024 * 1024);
    }

    @Test
    public void zeroOrNegativeChargeDoesNotConsumeQuota() {
        ProcessInflateBudget.overrideBytesPerSecondForTest(100);
        assertTrue(ProcessInflateBudget.tryAcquire(0));
        assertTrue(ProcessInflateBudget.tryAcquire(-5));
        assertEquals("负数/零不得累加（否则脏输入会把额度提前耗光）",
                0, ProcessInflateBudget.bytesInCurrentWindow());
        assertTrue(ProcessInflateBudget.tryAcquire(100));
    }
}
