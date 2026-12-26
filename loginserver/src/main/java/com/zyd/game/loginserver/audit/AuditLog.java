package com.zyd.game.loginserver.audit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 登录网关的<b>审计日志</b>：只记录「哪个环境、谁、对什么动作、结果如何」，不记录凭据与个人信息。
 *
 * <p><b>固定字段</b>：{@code env} / {@code action} / {@code client} / {@code accountId} /
 * {@code zoneId} / {@code outcome}。accountId 与 zoneId 是内部标识，可以记；token、姓名、身份证
 * 一律经 {@link Redaction} 变成类型与长度。
 *
 * <p><b>每个环境一个实例</b>：构造时固定环境 id，所有记录都带 {@code env={}}，便于多环境同进程审计。
 *
 * <p><b>为什么单独一个类</b>：让「能记什么」有一个集中审查点。散在各个控制器里的
 * {@code log.info("... {}", request)} 是最容易把整个请求体（含 token）打出去的做法。
 */
public final class AuditLog {

    private static final Logger LOG = LoggerFactory.getLogger("login.audit");

    private final int envId;

    public AuditLog(int envId) {
        if (envId <= 0) {
            throw new IllegalArgumentException("envId 必须为正整数：" + envId);
        }
        this.envId = envId;
    }

    public int envId() {
        return envId;
    }

    public void authSucceeded(String client, long accountId) {
        LOG.info("env={} action=login.auth client={} accountId={} outcome=ok", envId, client, accountId);
    }

    public void authRejected(String client, String platform) {
        LOG.info("env={} action=login.auth client={} platform={} outcome=rejected", envId, client, platform);
    }

    public void authFailed(String client, String reason) {
        LOG.warn("env={} action=login.auth client={} outcome=failed reason={}", envId, client, reason);
    }

    public void chooseSucceeded(String client, long accountId, long userId, int zoneId) {
        chooseSucceeded(client, accountId, userId, zoneId, null);
    }

    public void chooseSucceeded(String client, long accountId, long userId, int zoneId, String group) {
        LOG.info("env={} action=login.choose client={} accountId={} userId={} zoneId={} outcome=ok group={}",
                envId, client, accountId, userId, zoneId, groupOr(group));
    }

    public void chooseRejected(String client, long accountId, int zoneId, String reason) {
        chooseRejected(client, accountId, zoneId, reason, null);
    }

    public void chooseRejected(String client, long accountId, int zoneId, String reason, String group) {
        LOG.info("env={} action=login.choose client={} accountId={} zoneId={} outcome=rejected reason={} group={}",
                envId, client, accountId, zoneId, reason, groupOr(group));
    }

    public void chooseFailed(String client, long accountId, int zoneId, String reason) {
        chooseFailed(client, accountId, zoneId, reason, null);
    }

    public void chooseFailed(String client, long accountId, int zoneId, String reason, String group) {
        LOG.warn("env={} action=login.choose client={} accountId={} zoneId={} outcome=failed reason={} group={}",
                envId, client, accountId, zoneId, reason, groupOr(group));
    }

    public void zoneListFailed(String client, String reason) {
        zoneListFailed(client, reason, null);
    }

    public void zoneListFailed(String client, String reason, String group) {
        LOG.warn("env={} action=login.zones client={} outcome=failed reason={} group={}",
                envId, client, reason, groupOr(group));
    }

    public void zoneLastLoginFailed(String client, long accountId, String reason) {
        LOG.warn("env={} action=login.zones client={} accountId={} field=lastLogin outcome=unavailable reason={}",
                envId, client, accountId, reason);
    }

    public void rolesSucceeded(String client, long accountId, int count) {
        LOG.info("env={} action=login.roles client={} accountId={} outcome=ok count={}",
                envId, client, accountId, count);
    }

    public void rolesFailed(String client, long accountId, String reason) {
        LOG.warn("env={} action=login.roles client={} accountId={} outcome=failed reason={}",
                envId, client, accountId, reason);
    }

    public void idCardSucceeded(String client, long accountId, boolean adult) {
        LOG.info("env={} action=login.authIdCard client={} accountId={} adult={} outcome=ok",
                envId, client, accountId, adult);
    }

    public void idCardRejected(String client, long accountId, String outcome) {
        LOG.info("env={} action=login.authIdCard client={} accountId={} outcome={}",
                envId, client, accountId, outcome);
    }

    public void idCardFailed(String client, long accountId, String reason) {
        LOG.warn("env={} action=login.authIdCard client={} accountId={} outcome=failed reason={}",
                envId, client, accountId, reason);
    }

    public void rateLimited(String client, String path) {
        LOG.warn("env={} action=rate_limit client={} path={} outcome=limited", envId, client, path);
    }

    /**
     * IP 号段命中并要求人机校验。只记类别与号段标签，不记玩家信息（此时还没认证）。
     */
    public void ipChallenged(String client, String kind, String label) {
        LOG.warn("env={} action=ip_risk client={} kind={} range={} outcome=challenge_required",
                envId, client, kind, label == null || label.isBlank() ? "-" : label);
    }

    public void webSessionInvalid(String client) {
        LOG.info("env={} action=login.authIdCard client={} outcome=invalid_web_session", envId, client);
    }

    /**
     * 已下发人机校验挑战。只记来源与难度，不记令牌与前缀（它们是一次性的）。
     */
    public void challengeIssued(String client, String source, int difficultyBits) {
        LOG.info("env={} action=challenge client={} source={} difficulty={} outcome=issued",
                envId, client, source, difficultyBits);
    }

    /**
     * 人机校验兑换结果。
     */
    public void challengeResult(String client, boolean passed) {
        LOG.info("env={} action=challenge client={} outcome={}", envId, client, passed ? "passed" : "failed");
    }

    /**
     * 信任分级评估结果：只记档位与设备账号数，不记设备 id。
     */
    public void trustEvaluated(String client, long accountId, String tier, long accountsOnDevice) {
        LOG.info("env={} action=trust client={} accountId={} tier={} accountsOnDevice={} outcome=ok",
                envId, client, accountId, tier, accountsOnDevice);
    }

    /**
     * 命中登录拒绝（GM 审核台下发）。
     *
     * <p>只记实体类别与截止时刻，<b>不记实体 id 之外的内容</b>；accountId 是内部标识，可以记。
     */
    public void loginDenied(String client, String entityType, long accountId, long untilMs) {
        LOG.warn("env={} action=login.deny client={} entity={} accountId={} untilMs={} outcome=denied",
                envId, client, entityType, accountId, untilMs);
    }

    /**
     * 准入判定按档位给出的结论（挑战 / 拒绝）。只记档位与原因，不记快照原文。
     */
    public void riskAdmission(String client, long accountId, String level, String reason, String outcome) {
        LOG.warn("env={} action=login.admission client={} accountId={} level={} reason={} outcome={}",
                envId, client, accountId, level, reason, outcome);
    }

    public void ticketInvalid(String client, String purpose, String action) {
        LOG.info("env={} action={} client={} ticketPurpose={} outcome=invalid_ticket",
                envId, action, client, purpose);
    }

    /**
     * 设备档案已记录。只记数量与是否新关联，<b>不记设备 id</b>：
     * 它是可关联到具体玩家的标识，排查时按 accountId 反查即可。
     */
    public void deviceProfiled(String client, long accountId, boolean newPair, long accountCount) {
        LOG.info("env={} action=device.profile client={} accountId={} newPair={} accountCount={} outcome=ok",
                envId, client, accountId, newPair, accountCount);
    }

    /**
     * 包体过滤未生效（fail-open）：未配置来源、查不到生效配置或包版本读取失败。
     *
     * <p>只记包 id 与原因，不记内部标签/配置内容。
     */
    public void packageFilterBypassed(String client, String packageId, String reason) {
        LOG.warn("env={} action=login.package client={} packageId={} outcome=bypassed reason={}",
                envId, client, packageId, reason);
    }

    /**
     * 包体规则拒绝选服（{@code ZONE_PACKAGE_DENIED}）。只记包 id 与区服 id。
     */
    public void packageDenied(String client, long accountId, int zoneId, String packageId) {
        packageDenied(client, accountId, zoneId, packageId, null);
    }

    public void packageDenied(String client, long accountId, int zoneId, String packageId, String group) {
        LOG.info("env={} action=login.choose client={} accountId={} zoneId={} packageId={} outcome=rejected reason=ZONE_PACKAGE_DENIED group={}",
                envId, client, accountId, zoneId, packageId, groupOr(group));
    }

    /** 组名缺失时回落到 default，保证既有字段与字段顺序不变（新字段只追加在行尾）。 */
    private static String groupOr(String group) {
        return group == null || group.isBlank() ? "default" : group.trim();
    }
}
