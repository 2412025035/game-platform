package com.zyd.game.risk;

/**
 * <b>一条白名单记录</b>。
 *
 * <p><b>为什么必须有 {@code environment}</b>：白名单是「免限制」的通行证，一条泄露到生产的
 * 白名单就是外挂后门。所以每条记录都绑定环境（如 {@code prod} / {@code test} / {@code bench}），
 * 只在当前环境匹配时才生效，生产环境默认不会命中压测白名单。
 *
 * <p><b>为什么必须有 {@code expireAtMillis}</b>：压测是临时的。默认一个压测周期（24h）后自动失效，
 * 避免长期残留。{@code 0} 表示永不过期，只允许运营手工审批的极少数场景使用。
 *
 * @param targetType   维度
 * @param targetValue  值（{@link WhitelistTargetType#IP_SEGMENT} 按前缀匹配，其余按全等）
 * @param environment  生效环境
 * @param expireAtMillis 过期时间（epoch 毫秒）；{@code 0} = 永不过期
 * @param operator     添加人（审计用）
 * @param reason       原因（审计用，例如「压测 windowbench 500 并发」）
 */
public record WhitelistEntry(WhitelistTargetType targetType, String targetValue, String environment,
                             long expireAtMillis, String operator, String reason) {

    public WhitelistEntry {
        if (targetType == null) {
            throw new IllegalArgumentException("targetType 必填");
        }
        if (targetValue == null || targetValue.isBlank()) {
            throw new IllegalArgumentException("targetValue 必填");
        }
        if (environment == null || environment.isBlank()) {
            throw new IllegalArgumentException("environment 必填：白名单必须绑定环境");
        }
    }

    /** 在当前环境、当前时刻是否仍有效。 */
    public boolean active(String currentEnvironment, long nowMillis) {
        if (!environment.equals(currentEnvironment)) {
            return false;
        }
        return expireAtMillis == 0L || expireAtMillis > nowMillis;
    }

    /** 这个值是否匹配给定的候选值（IP 段按前缀，其余全等）。 */
    public boolean matches(String candidate) {
        if (candidate == null) {
            return false;
        }
        return targetType == WhitelistTargetType.IP_SEGMENT
                ? candidate.startsWith(targetValue)
                : candidate.equals(targetValue);
    }
}
