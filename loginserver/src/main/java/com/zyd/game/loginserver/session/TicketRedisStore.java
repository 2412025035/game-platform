package com.zyd.game.loginserver.session;

import java.util.Objects;
import java.util.Optional;

import com.zyd.game.redis.RedisNode;

/** 两类短时票据共用的键格式与解析；用途由不同前缀隔离。 */
final class TicketRedisStore {

    private final RedisNode redis;
    private final SessionTokens tokens;
    private final int ttlSeconds;

    TicketRedisStore(RedisNode redis, SessionTokens tokens, int ttlSeconds) {
        this.redis = Objects.requireNonNull(redis, "redis");
        this.tokens = Objects.requireNonNull(tokens, "tokens");
        if (ttlSeconds <= 0) {
            throw new IllegalArgumentException("票据有效期必须为正（秒）：" + ttlSeconds);
        }
        this.ttlSeconds = ttlSeconds;
    }

    String issue(String prefix, long accountId) {
        return issueRotating(prefix, null, accountId);
    }

    String issueRotating(String prefix, String currentPrefix, long accountId) {
        if (accountId <= 0) {
            throw new IllegalArgumentException("accountId 必须为正：" + accountId);
        }
        String currentKey = currentPrefix == null ? null : String.format(currentPrefix, accountId);
        String previous = currentKey == null ? null : redis.get(currentKey);
        String ticket = tokens.newToken();
        redis.setex(String.format(prefix, ticket), Long.toString(accountId), ttlSeconds);
        if (currentKey != null) {
            redis.setex(currentKey, ticket, ttlSeconds);
            if (previous != null && !previous.isBlank() && !previous.equals(ticket)) {
                redis.del(String.format(prefix, previous));
            }
        }
        return ticket;
    }

    Optional<Long> find(String prefix, String ticket) {
        String raw = read(prefix, ticket, false);
        return parse(raw);
    }

    Optional<Long> consume(String prefix, String ticket) {
        String raw = read(prefix, ticket, true);
        return parse(raw);
    }

    void revoke(String prefix, String ticket) {
        if (valid(ticket)) {
            redis.del(String.format(prefix, ticket));
        }
    }

    private String read(String prefix, String ticket, boolean consume) {
        if (!valid(ticket)) {
            return null;
        }
        String key = String.format(prefix, ticket);
        return consume ? redis.getDel(key) : redis.get(key);
    }

    private static boolean valid(String ticket) {
        return ticket != null && !ticket.isBlank() && ticket.length() <= 250;
    }

    private static Optional<Long> parse(String raw) {
        if (raw == null) {
            return Optional.empty();
        }
        try {
            long accountId = Long.parseLong(raw);
            return accountId > 0 ? Optional.of(accountId) : Optional.empty();
        } catch (NumberFormatException e) {
            throw new IllegalStateException("票据记录格式非法");
        }
    }
}
