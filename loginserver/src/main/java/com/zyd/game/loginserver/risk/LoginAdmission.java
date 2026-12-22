package com.zyd.game.loginserver.risk;

import com.zyd.game.redis.RedisNode;
import com.zyd.game.risk.RiskDenyKeys;
import com.zyd.game.risk.RiskLevel;
import com.zyd.game.risk.RiskSnapshot;
import com.zyd.game.risk.RiskSnapshotCodec;
import com.zyd.game.risk.RiskSnapshotKeys;

/**
 * <b>登录准入</b>：在签发登录票之前读一次风控状态，决定「放行 / 要求验证 / 拒绝」。
 *
 * <h2>读什么</h2>
 * <ul>
 *   <li>{@code rs:deny:<type>:<id>}：GM 审核台下发的登录拒绝（账号与来源 IP）；</li>
 *   <li>{@code risk:snapshot:{group}}：决策面下发的档位快照（L4 挑战、L5 送审、L6 封禁）。</li>
 * </ul>
 *
 * <h2>失败方向：提高验证等级，而不是放行</h2>
 * 与游戏服的热路径相反（那边必须 fail-open，否则风控故障会让所有人不能玩），
 * 登录是「被刷即损失」的入口：Redis 读失败时返回 {@link Outcome#DEGRADED}，
 * 由调用方要求一次人机校验；校验器本身也不可用时登录会被拒绝（429），
 * <b>不会</b>让一个没有任何验证的新会话通过。
 *
 * <h2>为什么 L5 也要求验证</h2>
 * L5 是「送审」，运行期它的去处是审核队列（决策面写 {@code platform_gm.risk_review}），
 * 但登录入口不能给它开后门：要求验证既能让真人继续登录，又能挡住批量脚本。
 *
 * <p><b>并发</b>：{@link RedisNode} 线程安全；本类无状态。
 */
public final class LoginAdmission {

    /** 准入结论。 */
    public enum Outcome {
        /** 正常放行。 */
        ALLOW,
        /** 要求一次人机校验（L4/L5 或读取降级）。 */
        CHALLENGE,
        /** 拒绝登录（deny 镜像命中或 L6）。 */
        DENY
    }

    /**
     * 一次准入判定的结果。
     *
     * @param outcome     结论
     * @param level       来源档位（读不到时为 {@link RiskLevel#L0_NORMAL}）
     * @param entityType  触发拒绝的实体类型（{@code a}/{@code i}/{@code u}）；没有为 {@code null}
     * @param untilMs     拒绝截止毫秒；没有为 {@code 0}
     * @param reason      机器可读原因（审计与错误体）
     */
    public record Verdict(Outcome outcome, RiskLevel level, String entityType, long untilMs, String reason) {

        public boolean denied() {
            return outcome == Outcome.DENY;
        }

        public boolean requiresChallenge() {
            return outcome == Outcome.CHALLENGE;
        }
    }

    private final RedisNode redis;
    private final String snapshotGroup;

    public LoginAdmission(RedisNode redis, String snapshotGroup) {
        if (redis == null) {
            throw new IllegalArgumentException("redis 不能为 null：登录准入没有存储就只能拒绝");
        }
        this.redis = redis;
        this.snapshotGroup = snapshotGroup == null || snapshotGroup.isBlank()
                ? RiskSnapshotKeys.DEFAULT_GROUP : snapshotGroup.trim();
    }

    /**
     * 判定一次登录。
     *
     * @param clientIp  来源 IP（可空：空时跳过 IP 维度）
     * @param accountId 账号 id（{@code <= 0} 时跳过账号维度）
     */
    public Verdict evaluate(String clientIp, long accountId) {
        return evaluate(clientIp, accountId, snapshotGroup);
    }

    /**
     * 按指定快照分组判定一次登录（灰度：不同组读不同的 {@code risk:snapshot:{group}}）。
     *
     * @param clientIp      来源 IP（可空：空时跳过 IP 维度）
     * @param accountId     账号 id（{@code <= 0} 时跳过账号维度）
     * @param snapshotGroup 快照分组；空白取默认组
     */
    public Verdict evaluate(String clientIp, long accountId, String snapshotGroup) {
        String group = snapshotGroup == null || snapshotGroup.isBlank()
                ? RiskSnapshotKeys.DEFAULT_GROUP : snapshotGroup.trim();
        RiskSnapshot snapshot;
        try {
            snapshot = RiskSnapshotCodec.decode(redis.get(RiskSnapshotKeys.key(group)));
        } catch (RuntimeException e) {
            // 降级：不放行「无验证」的登录，见类注释。
            return new Verdict(Outcome.CHALLENGE, RiskLevel.L0_NORMAL, null, 0L, "snapshot_unavailable");
        }
        // 1) 拒绝镜像优先：它是运营/人工处置，最高优先。
        Verdict deny = denyOf("a", Long.toString(accountId), accountId);
        if (deny != null) {
            return deny;
        }
        if (clientIp != null && !clientIp.isBlank()) {
            deny = denyOf("i", clientIp.trim(), accountId);
            if (deny != null) {
                return deny;
            }
        }
        // 2) 档位快照：取账号与 IP 的较高者。
        RiskLevel level = RiskLevel.L0_NORMAL;
        if (accountId > 0) {
            level = higher(level, snapshot.levelOf("a", Long.toString(accountId)));
        }
        if (clientIp != null && !clientIp.isBlank()) {
            level = higher(level, snapshot.levelOf("i", clientIp.trim()));
        }
        if (level.ordinal() >= RiskLevel.L6_BAN.ordinal()) {
            return new Verdict(Outcome.DENY, level, "a", 0L, "risk_level_ban");
        }
        if (level.ordinal() >= RiskLevel.L4_CHALLENGE.ordinal()) {
            return new Verdict(Outcome.CHALLENGE, level, null, 0L, "risk_level_" + level.name());
        }
        return new Verdict(Outcome.ALLOW, level, null, 0L, "ok");
    }

    /** 命中拒绝镜像时返回 DENY 结论，否则 {@code null}。读失败同样降级为 CHALLENGE。 */
    private Verdict denyOf(String type, String id, long accountId) {
        if (id == null || id.isBlank() || ("a".equals(type) && accountId <= 0)) {
            return null;
        }
        long until;
        try {
            String raw = redis.get(RiskDenyKeys.key(type, id));
            until = raw == null ? 0L : parseUntil(raw);
        } catch (RuntimeException e) {
            return new Verdict(Outcome.CHALLENGE, RiskLevel.L0_NORMAL, null, 0L, "deny_unavailable");
        }
        return until > 0L
                ? new Verdict(Outcome.DENY, RiskLevel.L6_BAN, type, until, "deny_mirror")
                : null;
    }

    private static long parseUntil(String raw) {
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            // 脏值等同没有拒绝：不能因为一个坏值挡住所有人（与 LoginDenyReader 一致）。
            return 0L;
        }
    }

    private static RiskLevel higher(RiskLevel a, RiskLevel b) {
        if (a == null) {
            return b == null ? RiskLevel.L0_NORMAL : b;
        }
        if (b == null) {
            return a;
        }
        return a.ordinal() >= b.ordinal() ? a : b;
    }
}
