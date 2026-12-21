package com.zyd.game.loginserver.api;

/** 人机校验兑换请求：挑战令牌 + 客户端找到的 nonce。 */
public record ChallengeRequest(String token, String nonce) {
}
