package com.zyd.game.engine.session;
import com.zyd.game.engine.api.session.SessionCloseReason;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * {@link SessionIdlePolicy} 的判定表。
 * <p>
 * 这些用例之所以能写成纯断言（不起服务器、不碰网络），是因为判定被抽成了
 * 只依赖 {@link SessionIdleView} 的纯函数 —— 这也是当初把它从
 * {@code SessionManager#checkSessionState} 的循环体里抽出来的目的。
 * <p>
 * 覆盖的四类边界：
 * <ol>
 *   <li>三条分支的优先级（未验证超时 &gt; 空闲踢出 &gt; 空闲事件）；</li>
 *   <li>空闲事件"首次触发 / 同一周期内不重复 / 跨周期补发"；</li>
 *   <li>补发上限与锚点"整轮结清"（挂起恢复后不留历史欠账）；</li>
 *   <li>要关会话的会话不会被再投一次空闲事件。</li>
 * </ol>
 */
public class SessionIdlePolicyTest {

    private static final long SEC = 1_000_000_000L;

    /**
     * 阈值：验证超时 3s / 空闲起始 10s / 事件周期 5s / 空闲踢出 60s。
     */
    private static final long VALIDATE_TIMEOUT_NS = 3 * SEC;
    private static final long IDLE_START_NS = 10 * SEC;
    private static final long IDLE_PERIOD_NS = 5 * SEC;
    private static final long IDLE_KICK_NS = 60 * SEC;

    private final SessionIdlePolicy policy =
            SessionIdlePolicy.of(VALIDATE_TIMEOUT_NS, IDLE_START_NS, IDLE_PERIOD_NS, IDLE_KICK_NS);

    @Test
    public void unvalidatedSessionBeforeTimeoutDoesNothing() {
        FakeSession session = new FakeSession().registeredAt(0).lastRequestAt(0);

        assertEquals(SessionIdlePolicy.Decision.NONE, policy.evaluate(session, 2 * SEC));
    }

    @Test
    public void unvalidatedSessionPastTimeoutIsClosedWithValidateTimeout() {
        FakeSession session = new FakeSession().registeredAt(0).lastRequestAt(0);

        SessionIdlePolicy.Decision decision = policy.evaluate(session, 4 * SEC);

        assertTrue(decision.needClose());
        assertEquals(SessionCloseReason.VALIDATE_TIMEOUT, decision.closeReason());
        assertEquals("关会话的分支不得同时投递空闲事件", 0, decision.idleEventCount());
    }

    @Test
    public void validateTimeoutTakesPrecedenceOverIdleKickOut() {
        // 既没验证、又空闲到超过踢出时长：必须报"未验证超时"，顺序反了会改变运维看到的关闭原因
        FakeSession session = new FakeSession().registeredAt(0).lastRequestAt(0);

        SessionIdlePolicy.Decision decision = policy.evaluate(session, 1000 * SEC);

        assertEquals(SessionCloseReason.VALIDATE_TIMEOUT, decision.closeReason());
    }

    @Test
    public void validatedAndActiveSessionDoesNothing() {
        FakeSession session = new FakeSession().validated().registeredAt(0).lastRequestAt(50 * SEC);

        assertEquals(SessionIdlePolicy.Decision.NONE, policy.evaluate(session, 55 * SEC));
    }

    @Test
    public void validatedSessionIdleBeyondKickOutIsClosed() {
        FakeSession session = new FakeSession().validated().registeredAt(0).lastRequestAt(0);

        SessionIdlePolicy.Decision decision = policy.evaluate(session, 61 * SEC);

        assertTrue(decision.needClose());
        assertEquals(SessionCloseReason.IDLE_KICK_OUT, decision.closeReason());
    }

    @Test
    public void firstIdleEntryEmitsOneEventAndSetsAnchor() {
        FakeSession session = new FakeSession().validated().registeredAt(0).lastRequestAt(0);

        SessionIdlePolicy.Decision decision = policy.evaluate(session, 11 * SEC);

        assertFalse(decision.needClose());
        assertEquals(1, decision.idleEventCount());
        assertEquals("首次进入空闲区间要把锚点钉在本次扫描时刻", 11 * SEC, session.getLatestIdleTriggerTimeNS());
    }

    @Test
    public void secondScanInsideSamePeriodEmitsNothing() {
        FakeSession session = new FakeSession().validated().registeredAt(0).lastRequestAt(0).idleAnchorAt(11 * SEC);

        // 距锚点 2s < 事件周期 5s：round 为 0，不应重复投递
        assertEquals(SessionIdlePolicy.Decision.NONE, policy.evaluate(session, 13 * SEC));
        assertEquals(11 * SEC, session.getLatestIdleTriggerTimeNS());
    }

    @Test
    public void anchorAdvancesByWholeRoundsAndEmitsThatManyEvents() {
        FakeSession session = new FakeSession().validated().registeredAt(0).lastRequestAt(0).idleAnchorAt(11 * SEC);

        // 距锚点 10s = 2 个周期
        SessionIdlePolicy.Decision decision = policy.evaluate(session, 21 * SEC);

        assertEquals(2, decision.idleEventCount());
        assertEquals(21 * SEC, session.getLatestIdleTriggerTimeNS());
    }

    @Test
    public void burstIsCappedButAnchorStillSettles() {
        // 单独一套阈值：空闲踢出必须足够大，否则会话会先被踢掉
        //（判定是互斥的 if/else，踢出优先级高于空闲事件）—— 这一点本身由上面的用例覆盖。
        long idlePeriodNS = SEC;
        SessionIdlePolicy burstPolicy =
                SessionIdlePolicy.of(VALIDATE_TIMEOUT_NS, IDLE_START_NS, idlePeriodNS, 10_000 * SEC);
        FakeSession session = new FakeSession().validated().registeredAt(0).lastRequestAt(0).idleAnchorAt(11 * SEC);

        // 距锚点 500 个周期：事件被截到 100 条，但锚点必须推进到"本次扫描时刻"，
        // 否则下一个周期又会看到同样的欠账，变成每轮都刷 100 条
        long now = 11 * SEC + 500 * idlePeriodNS;
        SessionIdlePolicy.Decision decision = burstPolicy.evaluate(session, now);

        assertEquals(100, decision.idleEventCount());
        assertEquals(now, session.getLatestIdleTriggerTimeNS());

        // 下一轮：锚点已结清，什么都不做
        assertEquals(SessionIdlePolicy.Decision.NONE, burstPolicy.evaluate(session, now + idlePeriodNS / 2));
    }

    /**
     * 假会话：只实现判定需要的 5 个读数，因此不需要 Netty Channel。
     */
    private static final class FakeSession implements SessionIdleView {

        private boolean validated;
        private long registerTimeNS;
        private long latestRqstTimeNS;
        private long idleAnchorNS;

        FakeSession validated() {
            this.validated = true;
            return this;
        }

        FakeSession registeredAt(long ns) {
            this.registerTimeNS = ns;
            return this;
        }

        FakeSession lastRequestAt(long ns) {
            this.latestRqstTimeNS = ns;
            return this;
        }

        FakeSession idleAnchorAt(long ns) {
            this.idleAnchorNS = ns;
            return this;
        }

        @Override
        public boolean isValidated() {
            return validated;
        }

        @Override
        public long getRegisterTimeNS() {
            return registerTimeNS;
        }

        @Override
        public long getLatestRqstTimeNS() {
            return latestRqstTimeNS;
        }

        @Override
        public long getLatestIdleTriggerTimeNS() {
            return idleAnchorNS;
        }

        @Override
        public void setLatestIdleTriggerTimeNS(long latestIdleTriggerTimeNS) {
            this.idleAnchorNS = latestIdleTriggerTimeNS;
        }
    }
}
