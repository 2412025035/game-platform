package com.zyd.game.loginserver.session;

import java.util.Optional;

import com.zyd.game.redis.RedisNode;

/**
 * 登录后的选服凭证：5 分钟、绑定 accountId、在 TTL 内可重复读取。
 *
 * <p>它不是游戏会话 token，也不能用于实名。重复选服是合法操作（重选/失败重试），
 * 真正的一次性语义只属于 {@link IdCardTicketStore}。
 */
public final class LoginTicketStore {

    static final String PREFIX = "lt_%s";
    private static final String CURRENT_PREFIX = "ltc_%s";

    private final TicketRedisStore store;

    public LoginTicketStore(RedisNode redis, SessionTokens tokens, int ttlSeconds) {
        this.store = new TicketRedisStore(redis, tokens, ttlSeconds);
    }

    public String issue(long accountId) {
        return store.issueRotating(PREFIX, CURRENT_PREFIX, accountId);
    }

    public Optional<Long> find(String ticket) {
        return store.find(PREFIX, ticket);
    }

    public void revoke(String ticket) {
        store.revoke(PREFIX, ticket);
    }
}
