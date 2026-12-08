package com.zyd.game.engine.transport.kcp;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * P1-2（backlog 第 12 条）：按需调度的<b>纯函数</b>判据。
 *
 * <h2>它守什么</h2>
 * 时间轮的全部收益来自一条规则：<b>没有待办就不挂定时器</b>。这条规则如果退化成
 * "永远挂 {@code now} 或 {@code now + 1ms}"，空闲连接会忙等（比改造前更糟）；
 * 退化成"永远不挂"，ACK 与重传就永远发不出去（表现为"客户端偶尔收不到包"）。
 * <p>
 * 回绕安全由 {@link KcpTicker#delta(int, int)} 保证：32 位毫秒约 49 天回绕一次，
 * 直接比大小会在回绕点把"刚到期"判成"很久以前"。
 *
 * <p><b>1:1 敏感性验证</b>：把 {@link KcpTicker#computeNextDueMs} 的 {@code !pendingOutput}
 * 分支删掉（永远返回 {@code now + interval}），{@link #noPendingOutputMeansNoTimer()} 失败。
 *
 * <p>并发约定：纯函数，无状态。
 */
public class KcpTickerTest {

    @Test
    public void noPendingOutputMeansNoTimer() {
        assertEquals("没有待发/待确认/待回 ACK 时必须不挂定时器（否则空闲连接会一直空转）",
                KcpTicker.NO_TIMER, KcpTicker.computeNextDueMs(12345, 10, false));
    }

    @Test
    public void pendingOutputWakesAtNextInterval() {
        assertEquals("有 todo 时在下一个刷新点醒（与改造前的 10ms 节奏一致）",
                12345 + 10, KcpTicker.computeNextDueMs(12345, 10, true));
    }

    @Test
    public void intervalIsClampedToAtLeastOneMs() {
        assertEquals("interval 配置异常（<=0）时至少 1ms，避免 0 延迟忙转",
                1000 + 1, KcpTicker.computeNextDueMs(1000, 0, true));
        assertEquals(1000 + 1, KcpTicker.computeNextDueMs(1000, -5, true));
    }

    @Test
    public void deltaIsWrapSafeAcrossIntBoundary() {
        // 49 天回绕点：MAX -> MIN 的差应为 +1（而不是一个巨大的负数）
        assertEquals(1, KcpTicker.delta(Integer.MIN_VALUE, Integer.MAX_VALUE));
        assertEquals(-1, KcpTicker.delta(Integer.MAX_VALUE, Integer.MIN_VALUE));
        assertEquals(0, KcpTicker.delta(7, 7));
    }
}
