package com.zyd.game.loginserver.challenge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import com.zyd.game.loginserver.session.SessionTokens;
import com.zyd.game.loginserver.testsupport.FakeRedisNode;
import com.zyd.game.risk.ProofOfWork;

/** 挑战签发、绑定地址、一次性与通过标记。 */
class ChallengeServiceTest {

    private static final int DIFFICULTY = 8;
    private static final String CLIENT = "10.0.0.1";

    private final FakeRedisNode redis = new FakeRedisNode();
    private final ChallengeService service = new ChallengeService(redis, new SessionTokens(),
            DIFFICULTY, 300, 1800);

    @Test
    void solvesOnceAndMarksClientPassed() {
        ChallengeService.Challenge challenge = service.issue(CLIENT).orElseThrow();
        assertFalse(service.passed(CLIENT));

        assertTrue(service.verify(challenge.token(), solve(challenge.prefix()), CLIENT));
        assertTrue(service.passed(CLIENT));
    }

    @Test
    void tokenIsSingleUse() {
        ChallengeService.Challenge challenge = service.issue(CLIENT).orElseThrow();
        String nonce = solve(challenge.prefix());
        assertTrue(service.verify(challenge.token(), nonce, CLIENT));
        // 同一个解再兑换一次：挑战已被 getDel 消费。
        assertFalse(service.verify(challenge.token(), nonce, CLIENT));
    }

    @Test
    void rejectsWrongClientNonceAndUnknownToken() {
        ChallengeService.Challenge challenge = service.issue(CLIENT).orElseThrow();
        String nonce = solve(challenge.prefix());
        assertFalse(service.verify(challenge.token(), nonce, "10.0.0.2"));
        // 地址不符时挑战已被消费，原地址也不能再用。
        assertFalse(service.verify(challenge.token(), nonce, CLIENT));

        ChallengeService.Challenge second = service.issue(CLIENT).orElseThrow();
        assertFalse(service.verify(second.token(), "not-a-solution", CLIENT));
        assertFalse(service.verify("unknown", nonce, CLIENT));
        assertFalse(service.verify(null, nonce, CLIENT));
    }

    @Test
    void expiredChallengeIsRejected() {
        ChallengeService.Challenge challenge = service.issue(CLIENT).orElseThrow();
        String nonce = solve(challenge.prefix());
        redis.advanceSeconds(301);
        assertFalse(service.verify(challenge.token(), nonce, CLIENT));
    }

    @Test
    void passedMarkExpires() {
        ChallengeService.Challenge challenge = service.issue(CLIENT).orElseThrow();
        assertTrue(service.verify(challenge.token(), solve(challenge.prefix()), CLIENT));
        redis.advanceSeconds(1801);
        assertFalse(service.passed(CLIENT));
    }

    @Test
    void storageFailureIsFailOpenOnIssueAndClosedOnVerify() {
        FakeRedisNode broken = new FakeRedisNode() {
            @Override
            public String setex(String key, String value, int seconds) {
                throw new IllegalStateException("redis unavailable");
            }

            @Override
            public String getDel(String key) {
                throw new IllegalStateException("redis unavailable");
            }
        };
        ChallengeService failing = new ChallengeService(broken, new SessionTokens(), DIFFICULTY, 300, 1800);
        assertTrue(failing.issue(CLIENT).isEmpty());
        assertFalse(failing.verify("token", "nonce", CLIENT));
    }

    @Test
    void difficultyIsExposed() {
        assertEquals(DIFFICULTY, service.difficultyBits());
    }

    @Test
    void deviceClassCanOnlyRaiseDifficulty() {
        ChallengeService tiered = new ChallengeService(redis, new SessionTokens(), DIFFICULTY, 300, 1800,
                java.util.Map.of("low", 4, "mid", DIFFICULTY, "high", 12));
        assertEquals(DIFFICULTY, tiered.issue(CLIENT, "low").orElseThrow().difficultyBits(),
                "低端机提示不能把难度降到基准以下");
        assertEquals(DIFFICULTY, tiered.issue(CLIENT, null).orElseThrow().difficultyBits());
        assertEquals(DIFFICULTY, tiered.issue(CLIENT, "unknown").orElseThrow().difficultyBits());
        assertEquals(12, tiered.issue(CLIENT, "high").orElseThrow().difficultyBits());
    }

    private static String solve(String prefix) {
        for (int i = 0; i < 1_000_000; i++) {
            String nonce = Integer.toString(i);
            if (ProofOfWork.verify(prefix, DIFFICULTY, nonce)) {
                return nonce;
            }
        }
        throw new AssertionError("在预算内没找到解");
    }
}
