package com.zyd.game.loginserver.session;

import java.util.Optional;

import com.zyd.game.redis.RedisNode;

/** 实名专用票据：原子 GETDEL，无论核验业务成败都只能使用一次。 */
public final class IdCardTicketStore {

    static final String PREFIX = "it_%s";
    private static final String CURRENT_PREFIX = "itc_%s";

    private final TicketRedisStore store;

    public IdCardTicketStore(RedisNode redis, SessionTokens tokens, int ttlSeconds) {
        this.store = new TicketRedisStore(redis, tokens, ttlSeconds);
    }

    public String issue(long accountId) {
        return store.issueRotating(PREFIX, CURRENT_PREFIX, accountId);
    }

    public Optional<Long> consume(String ticket) {
        return store.consume(PREFIX, ticket);
    }
}
