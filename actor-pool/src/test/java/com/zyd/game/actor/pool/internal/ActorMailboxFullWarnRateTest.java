package com.zyd.game.actor.pool.internal;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * "邮箱满"告警限流的判定：<b>首次必打、之后按间隔限流、时钟回拨不许静默</b>。
 *
 * <h2>为什么单独测这个纯函数</h2>
 * 限流的本体在 {@code ActorMailbox#warnMailboxFull}，但它依赖日志输出 —— 抓日志要引入日志实现依赖，
 * 而"该不该打"才是唯一有分支的逻辑。所以我把判定抽成
 * {@link ActorRuntimeDefaults#shouldWarnMailboxFull(long, long)}，在这里直接断言。
 *
 * <h2>为什么"时钟回拨必须打"是一条独立用例</h2>
 * 若判定写成 {@code now - last >= interval}，时钟回拨后差值为负 → 一直不满足 → <b>永久静默</b>。
 * 而背压恰恰是最需要被看见的状态：宁可多打一条 WARN，也不能让告警在时钟纠正前消失。
 *
 * <h2>并发约定</h2>
 * 纯函数，无共享状态；JUnit 默认单线程。
 */
public class ActorMailboxFullWarnRateTest {

    @Test
    public void firstRejectionAlwaysWarns() {
        assertTrue("从未告警过（last=0）时第一次拒绝必须打出来",
                ActorRuntimeDefaults.shouldWarnMailboxFull(0L, 1_000L));
    }

    @Test
    public void rejectionsWithinIntervalAreSuppressed() {
        long last = 1_000L;
        long justBefore = last + ActorRuntimeDefaults.MAILBOX_FULL_WARN_INTERVAL_MS - 1;
        assertFalse("间隔内（差 1ms）不应重复告警，否则持续背压会刷爆日志",
                ActorRuntimeDefaults.shouldWarnMailboxFull(last, justBefore));
    }

    @Test
    public void warnsAgainAfterInterval() {
        long last = 1_000L;
        long due = last + ActorRuntimeDefaults.MAILBOX_FULL_WARN_INTERVAL_MS;
        assertTrue("间隔到点必须再打一条（否则背压会从'刷屏'变成'看不见'）",
                ActorRuntimeDefaults.shouldWarnMailboxFull(last, due));
    }

    @Test
    public void clockRollbackWarnsInsteadOfGoingSilent() {
        assertTrue("时钟回拨（now < last）时必须再打一条：否则要等时钟追上才恢复告警，那段时间背压完全不可见",
                ActorRuntimeDefaults.shouldWarnMailboxFull(5_000L, 1_000L));
    }

    @Test
    public void intervalIsPositive() {
        assertTrue("限流间隔必须为正，否则判定退化成'每次都打'",
                ActorRuntimeDefaults.MAILBOX_FULL_WARN_INTERVAL_MS > 0L);
    }
}
