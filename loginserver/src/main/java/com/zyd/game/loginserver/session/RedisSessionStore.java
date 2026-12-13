package com.zyd.game.loginserver.session;

import java.time.Clock;
import java.util.Optional;
import java.util.Objects;

import com.zyd.game.redis.RedisNode;

/**
 * Redis 会话存储：{@code st_{token}} 是会话事实，{@code si_{userId}} 指向当前 token。
 *
 * <p>签发顺序保证「当前 si_ 指向的 st_ 一定已经完整写入」：
 * 先 SETEX 新 st_，再用 compare-and-set 替换 si_，成功后才删除旧 st_。
 * CAS 失败说明另一个登录请求抢先轮换：删除本次未生效的 st_ 并抛并发冲突，
 * 绝不删除胜方 token。崩溃留下的孤儿 st_ 只占空间，由 TTL 清理。
 */
public final class RedisSessionStore implements SessionStore {

    private static final String FIELD_SEPARATOR = "|";

    private final RedisNode redis;
    private final SessionTokens tokens;
    private final Clock clock;
    private final int ttlSeconds;

    public RedisSessionStore(RedisNode redis, SessionTokens tokens, Clock clock, int ttlSeconds) {
        this.redis = Objects.requireNonNull(redis, "redis");
        this.tokens = Objects.requireNonNull(tokens, "tokens");
        this.clock = Objects.requireNonNull(clock, "clock");
        if (ttlSeconds <= 0) {
            throw new IllegalArgumentException("会话有效期必须为正（秒）：" + ttlSeconds);
        }
        this.ttlSeconds = ttlSeconds;
    }

    @Override
    public String issue(SessionRecord record) {
        Objects.requireNonNull(record, "record");
        String sessionKey = SessionKeys.of(SessionKeys.SESSION_ID_PREFIX, record.userId());
        String previous = redis.get(sessionKey);

        long now = clock.millis();
        SessionRecord stamped = new SessionRecord(record.userId(), record.accountId(), record.ip(),
                record.zoneId(), now);
        String token = tokens.newToken();
        String tokenKey = SessionKeys.of(SessionKeys.TOKEN_PREFIX, token);
        redis.setex(tokenKey, encode(stamped), ttlSeconds);

        boolean switched = redis.compareAndSet(sessionKey, previous, token, ttlSeconds);
        if (!switched) {
            redis.del(tokenKey);
            throw new ConcurrentSessionRotationException("同一用户的会话已被另一个登录请求轮换，请重试选服");
        }
        if (previous != null && !previous.isBlank() && !previous.equals(token)) {
            redis.del(SessionKeys.of(SessionKeys.TOKEN_PREFIX, previous));
        }
        return token;
    }

    @Override
    public Optional<SessionRecord> find(String token) {
        if (token == null || token.isBlank()) {
            return Optional.empty();
        }
        String raw = redis.get(SessionKeys.of(SessionKeys.TOKEN_PREFIX, token));
        return raw == null ? Optional.empty() : Optional.of(decode(raw));
    }

    @Override
    public boolean revoke(String token) {
        if (token == null || token.isBlank()) {
            return false;
        }
        String tokenKey = SessionKeys.of(SessionKeys.TOKEN_PREFIX, token);
        String raw = redis.get(tokenKey);
        if (raw == null) {
            return false;
        }
        SessionRecord record = decode(raw);
        String sessionKey = SessionKeys.of(SessionKeys.SESSION_ID_PREFIX, record.userId());
        return redis.compareAndDeleteBoth(sessionKey, tokenKey, token);
    }

    private static String encode(SessionRecord record) {
        return record.userId() + FIELD_SEPARATOR + record.accountId() + FIELD_SEPARATOR
                + record.ip() + FIELD_SEPARATOR + record.zoneId() + FIELD_SEPARATOR + record.createTimeMs();
    }

    private static SessionRecord decode(String raw) {
        String[] parts = raw.split("\\" + FIELD_SEPARATOR, -1);
        if (parts.length != 5) {
            throw new IllegalStateException("会话记录格式非法（期望 5 段）");
        }
        long userId = Long.parseLong(parts[0]);
        long accountId = Long.parseLong(parts[1]);
        int zoneId = Integer.parseInt(parts[3]);
        if (userId <= 0 || accountId <= 0 || zoneId <= 0) {
            throw new IllegalStateException("会话记录中的 id 非法");
        }
        return new SessionRecord(userId, accountId, parts[2], zoneId, Long.parseLong(parts[4]));
    }

    @Override
    public String toString() {
        return "RedisSessionStore[ttlSeconds=" + ttlSeconds + "]";
    }

    public static RedisSessionStore withSystemClock(RedisNode redis, int ttlSeconds) {
        return new RedisSessionStore(redis, new SessionTokens(), Clock.systemUTC(), ttlSeconds);
    }

    /** 并发轮换失败；控制器可映射为 409/503，客户端用原 loginTicket 重试。 */
    public static final class ConcurrentSessionRotationException extends IllegalStateException {
        public ConcurrentSessionRotationException(String message) {
            super(message);
        }
    }
}
