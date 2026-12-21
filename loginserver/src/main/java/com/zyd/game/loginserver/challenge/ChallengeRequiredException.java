package com.zyd.game.loginserver.challenge;

/**
 * <b>要求人机校验</b>：登录入口被限流或 IP 号段命中时抛出，由统一错误处理转成 429
 * 并带上挑战参数（令牌、前缀、难度）。
 *
 * <p>它不是「拒绝」：客户端解出 nonce 后调用 {@code /login/challenge} 兑换，
 * 再重发原登录请求即可通过。
 */
public final class ChallengeRequiredException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final transient ChallengeService.Challenge challenge;

    public ChallengeRequiredException(ChallengeService.Challenge challenge) {
        super("CHALLENGE_REQUIRED");
        this.challenge = challenge;
    }

    public ChallengeService.Challenge challenge() {
        return challenge;
    }
}
