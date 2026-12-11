package com.zyd.game.loginserver.session;

import java.time.Clock;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import com.zyd.game.redis.RedisNode;

/**
 * {@link SessionStore} 的 Redis 实现：<b>token 为索引、{@code si_} 为游戏服认的会话键</b>。
 *
 * <p><b>写入的形状</b>（节点 {@code session}，与游戏服共享同一实例）：
 * <ul>
 *   <li>{@code si_{userId}} → token（TTL = 会话时长）—— 游戏服登录时读它做比对；</li>
 *   <li>{@code st_{token}} → 会话事实（字段用 {@code |} 分隔；TTL 同上）—— 网关查询与撤销用；</li>
 *   <li>{@code sloc_{userId}} / {@code sploc_{userId}} → 位置值（由选服链路另行写入，见 {@code SessionLocation}）。</li>
 * </ul>
 *
 * <p><b>为什么 issue 先撤旧再写新</b>：同一用户同一时刻只允许一个有效会话。
 * 只写不撤会让两个 token 都指向同一个 {@code si_} 键，而游戏服只认最后那个 ——
 * 旧 token 在 {@code st_} 里仍然「查得到」，于是网关说有效、登录说无效，两边说法不一致。
 *
 * <p><b>并发</b>：{@link RedisNode} 线程安全；本类无可变状态。
 * 两个并发 issue 的最终结果是「后写者赢」，与游戏服「后登录者踢前一个」的语义一致。
 */
public final class RedisSessionStore implements SessionStore {

    private static final String FIELD_SEPARATOR = "|";

    private final RedisNode redis;
    private final SessionTokens tokens;
    private final Clock clock;
    private final int ttlSeconds;

    /**
     * @param redis      会话 Redis 节点（misc 的 {@code RedisNames.SESSION}）
     * @param tokens     token 生成器
     * @param clock      时钟（测试注入；过期由 Redis TTL 强制，时钟只用于记录签发时刻）
     * @param ttlSeconds 会话有效期（秒）；必须为正
     */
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
        // 先撤销该用户已有的会话（若有）：读 si_ 得旧 token，删掉它的 st_ 索引。
        String sessionKey = SessionKeys.of(SessionKeys.SESSION_ID_PREFIX, record.userId());
        String previous = redis.get(sessionKey);
        if (previous != null) {
            redis.del(SessionKeys.of(SessionKeys.TOKEN_PREFIX, previous));
        }

        long now = clock.millis();
        SessionRecord stamped = new SessionRecord(record.userId(), record.accountId(), record.ip(),
                record.zoneId(), now);
        String token = tokens.newToken();
        String tokenKey = SessionKeys.of(SessionKeys.TOKEN_PREFIX, token);

        redis.set(tokenKey, encode(stamped));
        redis.expire(tokenKey, ttlSeconds);
        redis.set(sessionKey, token);
        redis.expire(sessionKey, ttlSeconds);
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
        Optional<SessionRecord> record = find(token);
        Long removed = redis.del(SessionKeys.of(SessionKeys.TOKEN_PREFIX, token));
        if (record.isPresent()) {
            // 只在 si_ 仍指向这个 token 时才删，避免把用户刚签发的新会话误删。
            String sessionKey = SessionKeys.of(SessionKeys.SESSION_ID_PREFIX, record.get().userId());
            if (SessionTokens.constantTimeEquals(token, redis.get(sessionKey))) {
                redis.del(sessionKey);
            }
        }
        return removed != null && removed > 0;
    }

    private static String encode(SessionRecord record) {
        return record.userId() + FIELD_SEPARATOR + record.accountId() + FIELD_SEPARATOR
                + record.ip() + FIELD_SEPARATOR + record.zoneId() + FIELD_SEPARATOR + record.createTimeMs();
    }

    private static SessionRecord decode(String raw) {
        String[] parts = raw.split("\\" + FIELD_SEPARATOR, -1);
        if (parts.length != 5) {
            throw new IllegalStateException("会话记录格式非法（期望 5 段）：" + raw);
        }
        return new SessionRecord(Long.parseLong(parts[0]), Long.parseLong(parts[1]), parts[2],
                Integer.parseInt(parts[3]), Long.parseLong(parts[4]));
    }

    /** 诊断用：不打印 token 与会话内容。 */
    @Override
    public String toString() {
        return "RedisSessionStore[ttlSeconds=" + ttlSeconds + "]";
    }

    /** 供组合根注入时钟的工厂（Spring 配置里用）。 */
    public static RedisSessionStore withSystemClock(RedisNode redis, int ttlSeconds) {
        return new RedisSessionStore(redis, new SessionTokens(), Clock.systemUTC(), ttlSeconds);
    }

    /** 会话事实里参与 Redis 写入的全部字段（供用例断言）。 */
    static Map<String, String> fieldsOf(SessionRecord record) {
        return Map.of("userId", Long.toString(record.userId()), "zoneId", Integer.toString(record.zoneId()));
    }
}
