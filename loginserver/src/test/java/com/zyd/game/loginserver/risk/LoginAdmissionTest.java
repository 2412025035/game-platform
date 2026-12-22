package com.zyd.game.loginserver.risk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import com.zyd.game.loginserver.testsupport.FakeRedisNode;
import com.zyd.game.risk.RiskLevel;
import com.zyd.game.risk.RiskSnapshot;
import com.zyd.game.risk.RiskSnapshotCodec;
import com.zyd.game.risk.RiskSnapshotKeys;
import com.zyd.game.risk.RiskWhitelist;

/**
 * 准入判定：拒绝镜像优先、档位映射（L4/L5 挑战、L6 拒绝）、读失败降级为挑战而不是放行。
 */
class LoginAdmissionTest {

    private final FakeRedisNode redis = new FakeRedisNode();

    private final LoginAdmission admission = new LoginAdmission(redis, "default");

    @Test
    void cleanUserIsAllowed() {
        LoginAdmission.Verdict verdict = admission.evaluate("1.2.3.4", 100L);
        assertEquals(LoginAdmission.Outcome.ALLOW, verdict.outcome());
    }

    @Test
    void denyMirrorWins() {
        redis.set("rs:deny:a:100", "1999999");
        LoginAdmission.Verdict verdict = admission.evaluate("1.2.3.4", 100L);
        assertEquals(LoginAdmission.Outcome.DENY, verdict.outcome());
        assertEquals("a", verdict.entityType());
        assertEquals(1_999_999L, verdict.untilMs());
    }

    @Test
    void ipDenyApplies() {
        redis.set("rs:deny:i:1.2.3.4", "1999999");
        assertEquals(LoginAdmission.Outcome.DENY, admission.evaluate("1.2.3.4", 100L).outcome());
        assertEquals(LoginAdmission.Outcome.ALLOW, admission.evaluate("5.6.7.8", 100L).outcome());
    }

    @Test
    void l4AndL5RequireChallenge() {
        redis.set(RiskSnapshotKeys.key("default"),
                RiskSnapshotCodec.encode(new RiskSnapshot(java.util.Map.of(), java.util.Set.of(),
                        RiskWhitelist.EMPTY, java.util.Map.of(
                                new com.zyd.game.risk.EntityKey("a", "100"), RiskLevel.L4_CHALLENGE))));
        LoginAdmission.Verdict verdict = admission.evaluate(null, 100L);
        assertEquals(LoginAdmission.Outcome.CHALLENGE, verdict.outcome());
        assertEquals(RiskLevel.L4_CHALLENGE, verdict.level());

        redis.set(RiskSnapshotKeys.key("default"),
                RiskSnapshotCodec.encode(new RiskSnapshot(java.util.Map.of(), java.util.Set.of(),
                        RiskWhitelist.EMPTY, java.util.Map.of(
                                new com.zyd.game.risk.EntityKey("a", "100"), RiskLevel.L5_REVIEW))));
        assertEquals(LoginAdmission.Outcome.CHALLENGE, admission.evaluate(null, 100L).outcome());
    }

    @Test
    void l6IsDenied() {
        redis.set(RiskSnapshotKeys.key("default"),
                RiskSnapshotCodec.encode(new RiskSnapshot(java.util.Map.of(), java.util.Set.of(),
                        RiskWhitelist.EMPTY, java.util.Map.of(
                                new com.zyd.game.risk.EntityKey("a", "100"), RiskLevel.L6_BAN))));
        assertEquals(LoginAdmission.Outcome.DENY, admission.evaluate(null, 100L).outcome());
    }

    @Test
    void higherOfAccountAndIpWins() {
        redis.set(RiskSnapshotKeys.key("default"),
                RiskSnapshotCodec.encode(new RiskSnapshot(java.util.Map.of(), java.util.Set.of(),
                        RiskWhitelist.EMPTY, java.util.Map.of(
                                new com.zyd.game.risk.EntityKey("a", "100"), RiskLevel.L1_OBSERVE,
                                new com.zyd.game.risk.EntityKey("i", "1.2.3.4"), RiskLevel.L4_CHALLENGE))));
        assertEquals(LoginAdmission.Outcome.CHALLENGE, admission.evaluate("1.2.3.4", 100L).outcome());
    }

    @Test
    void redisFailureIsChallengeNotAllow() {
        FailingRedis failing = new FailingRedis();
        LoginAdmission.Verdict verdict = new LoginAdmission(failing, "default").evaluate("1.2.3.4", 100L);
        assertEquals(LoginAdmission.Outcome.CHALLENGE, verdict.outcome(),
                "存储不可用不能放行无验证的登录");
        assertTrue(verdict.reason().endsWith("unavailable"));
    }

    @Test
    void canaryGroupSnapshotIsIsolatedFromDefault() {
        // 同一 Redis 里两组各有快照：灰度组的 L6 不影响默认组（D4 快照隔离）。
        FakeRedisNode redis = new FakeRedisNode();
        redis.set(RiskSnapshotKeys.key("default"),
                RiskSnapshotCodec.encode(new RiskSnapshot(java.util.Map.of(), java.util.Set.of(),
                        RiskWhitelist.EMPTY, java.util.Map.of(
                                new com.zyd.game.risk.EntityKey("a", "100"), RiskLevel.L1_OBSERVE))));
        redis.set(RiskSnapshotKeys.key("canary-a"),
                RiskSnapshotCodec.encode(new RiskSnapshot(java.util.Map.of(), java.util.Set.of(),
                        RiskWhitelist.EMPTY, java.util.Map.of(
                                new com.zyd.game.risk.EntityKey("a", "100"), RiskLevel.L6_BAN))));
        LoginAdmission admission = new LoginAdmission(redis, "default");

        assertEquals(LoginAdmission.Outcome.ALLOW, admission.evaluate(null, 100L).outcome());
        assertEquals(LoginAdmission.Outcome.DENY, admission.evaluate(null, 100L, "canary-a").outcome());
        assertEquals(LoginAdmission.Outcome.ALLOW, admission.evaluate(null, 100L, "canary-b").outcome(),
                "未配置快照的灰度组读不到规则 = 全放行，不能继承默认组");
    }

    @Test
    void blankGroupFallsBackToDefault() {
        FakeRedisNode other = new FakeRedisNode();
        other.set(RiskSnapshotKeys.key("default"),
                RiskSnapshotCodec.encode(new RiskSnapshot(java.util.Map.of(), java.util.Set.of(),
                        RiskWhitelist.EMPTY, java.util.Map.of(
                                new com.zyd.game.risk.EntityKey("a", "100"), RiskLevel.L6_BAN))));
        assertEquals(LoginAdmission.Outcome.DENY, new LoginAdmission(other, " ").evaluate(null, 100L).outcome());
    }

    /** 读就失败的 Redis：验证降级方向。 */
    private static final class FailingRedis extends FakeRedisNode {
        @Override
        public String get(String key) {
            throw new IllegalStateException("redis down");
        }
    }
}
