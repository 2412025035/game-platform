package com.zyd.game.loginserver.session;

import java.util.Objects;
import java.util.Optional;

import com.zyd.game.redis.RedisNode;

/**
 * 登录后的<b>短时凭证</b>{@code webSessionId}：证明「刚完成渠道鉴权」。
 *
 * <p><b>为什么需要它</b>：实名、选服等后续接口不能只凭 {@code accountId}（那是猜得到的），
 * 也不能复用游戏会话 token（它还没签发、且面向游戏服）。短时的一次性凭证把
 * 「刚通过鉴权」这件事带过去。
 *
 * <p><b>为什么存服务端而不是签名</b>：撤销（登出、异常）是删一个键；
 * 而且它不携带账号信息，泄漏面更小。
 *
 * <p>键：{@code ws_{id}} → accountId，TTL 由存储强制。
 */
public final class WebSessionStore {

    private static final String PREFIX = "ws_%s";

    private final RedisNode redis;
    private final SessionTokens tokens;
    private final int ttlSeconds;

    /**
     * @param ttlSeconds 有效期（秒）；5 分钟是规划里的默认值
     */
    public WebSessionStore(RedisNode redis, SessionTokens tokens, int ttlSeconds) {
        this.redis = Objects.requireNonNull(redis, "redis");
        this.tokens = Objects.requireNonNull(tokens, "tokens");
        if (ttlSeconds <= 0) {
            throw new IllegalArgumentException("webSession 有效期必须为正（秒）：" + ttlSeconds);
        }
        this.ttlSeconds = ttlSeconds;
    }

    /** 为账号签发一个短时凭证。 */
    public String issue(long accountId) {
        String id = tokens.newToken();
        String key = String.format(PREFIX, id);
        redis.set(key, Long.toString(accountId));
        redis.expire(key, ttlSeconds);
        return id;
    }

    /** 校验并取回账号；不存在 / 过期返回空。 */
    public Optional<Long> find(String id) {
        if (id == null || id.isBlank()) {
            return Optional.empty();
        }
        String raw = redis.get(String.format(PREFIX, id));
        return raw == null ? Optional.empty() : Optional.of(Long.parseLong(raw));
    }

    /** 一次性使用：取回并删除（成功返回账号）。 */
    public Optional<Long> consume(String id) {
        Optional<Long> accountId = find(id);
        if (accountId.isPresent()) {
            redis.del(String.format(PREFIX, id));
        }
        return accountId;
    }
}
