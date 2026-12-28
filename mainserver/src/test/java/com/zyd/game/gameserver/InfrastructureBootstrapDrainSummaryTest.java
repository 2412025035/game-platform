package com.zyd.game.gameserver;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * 关服排空摘要的<b>解析</b>：{@code total=0} 与 {@code total=N} 要走不同的日志分支。
 *
 * <p><b>为什么要单测这三行</b>：{@code total=0} 是<b>正常形态</b>（会话已在传输层关闭时落库，
 * 见 {@code mainserver/docs/lifecycle-and-concurrency.md} §7.5），而 {@code total=N} 是<b>兜底命中</b>
 * （有会话没走正常关闭路径）—— 后者必须打 WARN，否则「兜底被用上了」这件事会被 INFO 淹掉。
 * 解析错了（例如把 {@code total=12} 读成 {@code 1}）就会让该报警的变成不报警。
 *
 * <p>取不到 {@code total=} 时返回 {@code -1}：宁可走 WARN 分支，也不要把一个读不懂的摘要当「没事」。
 */
public class InfrastructureBootstrapDrainSummaryTest {

    @Test
    public void shouldReadZero() {
        assertEquals(0, InfrastructureBootstrap.totalOf(
                "关服排空: total=0 flushed=0 failed=0 timedOut=false"));
    }

    @Test
    public void shouldReadMultiDigitTotals() {
        assertEquals("两位数不能被截成一位", 12, InfrastructureBootstrap.totalOf(
                "关服排空: total=12 flushed=12 failed=0 timedOut=false"));
        assertEquals(100, InfrastructureBootstrap.totalOf(
                "关服排空: total=100 flushed=99 failed=1 timedOut=false"));
    }

    @Test
    public void shouldReadTotalWithUnprocessedUsers() {
        assertEquals(8, InfrastructureBootstrap.totalOf(
                "关服排空: total=8 flushed=3 failed=0 timedOut=true notFlushed=[1, 2]"));
    }

    @Test
    public void shouldReturnMinusOneWhenTheSummaryIsUnreadable() {
        assertEquals("读不懂就走 WARN 分支", -1, InfrastructureBootstrap.totalOf("something else"));
        assertEquals(-1, InfrastructureBootstrap.totalOf("total=abc"));
        assertEquals(-1, InfrastructureBootstrap.totalOf(""));
    }
}
