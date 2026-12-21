package com.zyd.game.loginserver.challenge;

import java.util.Objects;
import java.util.Optional;

import com.zyd.game.loginserver.LoginProperties;
import com.zyd.game.loginserver.session.SessionTokens;
import com.zyd.game.redis.RedisNode;

/**
 * <b>人机校验挑战（工作量证明）的签发与确认</b>：挑战令牌一次性、短时、绑定客户端地址。
 *
 * <h2>为什么要绑定地址</h2>
 * 挑战令牌会出现在客户端的请求里。不绑定的话，一个算好的解可以被复制到任意机器上复用，
 * 批量刷号时反而省了成本。绑定解析出的客户端地址后，解只在「算它的那个出口」有效。
 * （地址可被 NAT 共享，这只降低复用价值，不构成身份证明。）
 *
 * <h2>为什么成功后要留一个「已通过」标记</h2>
 * 客户端被要求挑战后必须<b>重发登录请求</b>。把「通过」记成一个短时标记，
 * 下一次登录在同一地址上就能跳过挑战，而不是每次登录都再算一遍。
 *
 * <h2>一次性</h2>
 * 兑换用 {@code getDel}：同一个解只能成功一次，即使客户端并发重发也不会被重复放行。
 *
 * <h2>fail-open</h2>
 * 存储不可用时 {@link #issue} 返回空（调用方退回不挑战），{@link #verify} 判为不通过
 * （客户端可以重试）。登录入口不能因为风控存储抖动而整体不可用，也不能因为抖动而误放行。
 *
 * <p><b>并发</b>：依赖 {@link RedisNode} 的原子命令；本类无可变状态。
 */
public final class ChallengeService {

    /** 挑战键前缀：{@code ch_<token>} → {@code prefix|difficulty|client}。 */
    static final String CHALLENGE_PREFIX = "ch_%s";

    /** 通过标记键前缀：{@code chp_<client>} → {@code 1}。 */
    static final String PASSED_PREFIX = "chp_%s";

    private final RedisNode redis;
    private final SessionTokens tokens;
    private final int difficultyBits;
    private final int ttlSeconds;
    private final int passedTtlSeconds;

    /** 机型档位 → 难度（只升不降，见 {@link LoginProperties.Challenge#difficultyFor}）。 */
    private final java.util.function.ToIntFunction<String> difficultyForClass;

    /**
     * 固定难度（兼容旧装配：所有机型同一难度）。
     *
     * @param redis            会话 Redis
     * @param tokens           令牌生成（不透明随机串）
     * @param difficultyBits   工作量证明难度（前导零比特）
     * @param ttlSeconds       挑战有效期（秒）
     * @param passedTtlSeconds 通过标记有效期（秒）
     */
    public ChallengeService(RedisNode redis, SessionTokens tokens, int difficultyBits,
                            int ttlSeconds, int passedTtlSeconds) {
        this(redis, tokens, difficultyBits, ttlSeconds, passedTtlSeconds,
                java.util.Map.of());
    }

    /**
     * 按机型档位定难度。
     *
     * @param byClass 档位 → 难度（可空；实际难度 = max(基准, 档位难度)，客户端不能自选更低）
     */
    public ChallengeService(RedisNode redis, SessionTokens tokens, int difficultyBits,
                            int ttlSeconds, int passedTtlSeconds,
                            java.util.Map<String, Integer> byClass) {
        this.redis = Objects.requireNonNull(redis, "redis");
        this.tokens = Objects.requireNonNull(tokens, "tokens");
        if (difficultyBits < 0) {
            throw new IllegalArgumentException("难度不能为负：" + difficultyBits);
        }
        if (ttlSeconds <= 0 || passedTtlSeconds <= 0) {
            throw new IllegalArgumentException("挑战与通过标记的有效期必须为正");
        }
        this.difficultyBits = difficultyBits;
        this.ttlSeconds = ttlSeconds;
        this.passedTtlSeconds = passedTtlSeconds;
        java.util.Map<String, Integer> hints = byClass == null ? java.util.Map.of() : byClass;
        this.difficultyForClass = deviceClass -> {
            Integer hint = deviceClass == null ? null : hints.get(deviceClass);
            return hint == null ? difficultyBits : Math.max(difficultyBits, hint);
        };
    }

    /** 一次签发的挑战。 */
    public record Challenge(String token, String prefix, int difficultyBits) {
    }

    /**
     * 签发一个新挑战（基准难度）。
     *
     * @param client 客户端地址（绑定）
     * @return 挑战；存储不可用时为空（调用方退回不挑战）
     */
    public Optional<Challenge> issue(String client) {
        return issue(client, null);
    }

    /**
     * 签发一个新挑战。
     *
     * @param client      客户端地址（绑定）
     * @param deviceClass 机型档位提示（可空；只用于抬升难度，不可信）
     * @return 挑战；存储不可用时为空（调用方退回不挑战）
     */
    public Optional<Challenge> issue(String client, String deviceClass) {
        String token = tokens.newToken();
        String prefix = tokens.newToken();
        int difficulty = difficultyForClass.applyAsInt(deviceClass);
        // 前缀里不含分隔符：它是 base64url 随机串。
        String value = prefix + "|" + difficulty + "|" + (client == null ? "" : client);
        try {
            redis.setex(String.format(CHALLENGE_PREFIX, token), value, ttlSeconds);
            return Optional.of(new Challenge(token, prefix, difficulty));
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    /**
     * 兑换一个解。
     *
     * @param token  挑战令牌
     * @param nonce  客户端找到的 nonce
     * @param client 当前请求的客户端地址（必须与签发时一致）
     * @return 通过为 {@code true}；令牌无效/过期/地址不符/解不对/存储不可用均为 {@code false}
     */
    public boolean verify(String token, String nonce, String client) {
        if (token == null || token.isBlank() || client == null) {
            return false;
        }
        String raw;
        try {
            raw = redis.getDel(String.format(CHALLENGE_PREFIX, token));
        } catch (RuntimeException e) {
            return false;
        }
        if (raw == null) {
            return false;
        }
        String[] parts = raw.split("\\|", -1);
        if (parts.length != 3) {
            return false;
        }
        if (!parts[2].equals(client)) {
            return false;
        }
        int difficulty;
        try {
            difficulty = Integer.parseInt(parts[1]);
        } catch (NumberFormatException e) {
            return false;
        }
        if (!com.zyd.game.risk.ProofOfWork.verify(parts[0], difficulty, nonce)) {
            return false;
        }
        try {
            redis.setex(String.format(PASSED_PREFIX, client), "1", passedTtlSeconds);
        } catch (RuntimeException e) {
            // 标记写失败只影响「下次还要再挑战」，本次已经通过。
        }
        return true;
    }

    /**
     * 该地址近期是否已通过挑战。
     *
     * @param client 客户端地址
     * @return 通过为 {@code true}；存储不可用时为 {@code false}（保守：继续挑战）
     */
    public boolean passed(String client) {
        if (client == null || client.isBlank()) {
            return false;
        }
        try {
            String value = redis.get(String.format(PASSED_PREFIX, client));
            return value != null;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** 难度（运维展示用）。 */
    public int difficultyBits() {
        return difficultyBits;
    }
}
