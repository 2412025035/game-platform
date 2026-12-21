package com.zyd.game.gm.risk;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 风控审核台的配置（{@code gm.risk.*}）。
 *
 * <p><b>默认关闭</b>：{@code enabled=false} 时接口不存在（404），与运营参数、内容表同一约定 ——
 * 它需要 GM 管理库与一张额外的审核表，不是每个部署都有。
 *
 * <p><b>deny-mirror</b>：登录拒绝的 Redis 镜像需要连会话 Redis；不配 {@code host}
 * 时拒绝功能降级为「只写库、不下发」，并明确提示，而不是假装已经生效。
 *
 * @param enabled            是否启用
 * @param environment        本部署的环境名（白名单只在同名环境生效）
 * @param product            产品短名（信号键前缀 {@code rs:<product>:sig:...}；多款游戏共用一个 Redis 时用它隔离）
 * @param denyMirror         登录拒绝镜像的 Redis 配置
 * @param maxDenyHours       单次登录拒绝的最长时间（默认 30 天）：没有上限时「临时」会变永久
 * @param maxWhitelistHours  白名单单次最长有效期（默认 30 天）
 * @param decisionPlane      决策面（自动入队）的配置
 * @param policyFile         策略文件（{@code risk-policy.yml}）；空 = 内置默认
 */
@ConfigurationProperties(prefix = "gm.risk")
public record GmRiskProperties(boolean enabled, String environment, String product,
                               DenyMirror denyMirror, long maxDenyHours, long maxWhitelistHours,
                               DecisionPlane decisionPlane, String policyFile) {

    /** 未配置时的默认环境名：故意取一个不会与生产重合的值。 */
    public static final String DEFAULT_ENVIRONMENT = "local";

    public static final long DEFAULT_MAX_DENY_HOURS = 720L;

    public static final long DEFAULT_MAX_WHITELIST_HOURS = 720L;

    public GmRiskProperties {
        if (environment == null || environment.isBlank()) {
            environment = DEFAULT_ENVIRONMENT;
        }
        if (product == null || product.isBlank()) {
            product = com.zyd.game.risk.RiskEntitySignal.DEFAULT_PRODUCT;
        }
        // 环境名进库、进日志，只允许安全字符：它会被拼进提示与查询条件。
        if (!environment.matches("[A-Za-z0-9_.-]{1,16}")) {
            throw new IllegalArgumentException("gm.risk.environment 形态非法（需要 [A-Za-z0-9_.-]{1,16}）："
                    + environment);
        }
        if (maxDenyHours <= 0) {
            maxDenyHours = DEFAULT_MAX_DENY_HOURS;
        }
        if (maxWhitelistHours <= 0) {
            maxWhitelistHours = DEFAULT_MAX_WHITELIST_HOURS;
        }
        if (decisionPlane == null) {
            decisionPlane = DecisionPlane.disabled();
        }
    }

    /**
     * 登录拒绝镜像的 Redis 配置（与游戏服会话 Redis 指向同一个实例与逻辑库）。
     *
     * <p>没有口令与库号字段：{@code RedisNodeSpec} 不支持它们（现有部署都没有配置），
     * 需要时应当在 data-support 里统一加，而不是在 GM 里单独借连接绕过。
     *
     * @param host Redis 主机；空 = 不下发镜像
     * @param port 端口（默认 6379）
     */
    public record DenyMirror(String host, int port) {

        public boolean configured() {
            return host != null && !host.isBlank();
        }
    }

    /**
     * 决策面（自动入队）的配置。
     *
     * <p><b>默认关闭</b>：没有证据来源时它只会空转。开启后每 {@code periodSeconds} 秒跑一轮，
     * 把 L5 结论写进审核队列、L1..L4 写观察流水；同一结论在 {@code cooldownMinutes}
     * 内只落一次。
     *
     * @param enabled         是否启用
     * @param periodSeconds   周期（10..3600 秒；越界取默认 20）
     * @param cooldownMinutes 同一结论的冷却（分钟；必须为正）
     * @param snapshotGroup   快照分组（{@code risk:snapshot:{group}}；空白取 {@code default}）
     */
    public record DecisionPlane(boolean enabled, long periodSeconds, long cooldownMinutes,
                                String snapshotGroup) {

        public static DecisionPlane disabled() {
            return new DecisionPlane(false, 20L, 30L, com.zyd.game.risk.RiskSnapshotKeys.DEFAULT_GROUP);
        }

        public DecisionPlane {
            if (periodSeconds < 10 || periodSeconds > 3600) {
                periodSeconds = 20L;
            }
            if (cooldownMinutes <= 0) {
                cooldownMinutes = 30L;
            }
            if (snapshotGroup == null || snapshotGroup.isBlank()) {
                snapshotGroup = com.zyd.game.risk.RiskSnapshotKeys.DEFAULT_GROUP;
            }
        }
    }
}
