package com.zyd.game.loginserver.account;

/**
 * 账号与用户的<b>内部契约端口</b>：网关向状态所有者（游戏服）请求解析或创建。
 *
 * <p><b>为什么网关不自己写库</b>：账号与用户属于分片库，写权限在 {@code mainserver}
 * （见 docs/login-gateway-plan.md §6 与跨服设计里的权限隔离）。网关直连写库会绕过
 * 用户的所有者，产生「两个进程都认为自己是作者」的冲突。
 *
 * <p><b>幂等是契约的一部分</b>：同一 thirdAccount 重复登录必须得到同一个 accountId；
 * 同一 (accountId, zoneId) 必须得到同一个 userId。实现方负责保证。
 */
public interface AccountService {

    /**
     * 渠道账号 → accountId，不存在则创建。
     *
     * @param platform     平台标识（日志与审计用）
     * @param channelId    渠道数字 id（存储的键之一）
     * @param thirdAccount 渠道账号
     * @return accountId
     */
    long resolveOrCreateAccount(String platform, int channelId, String thirdAccount);

    /**
     * (accountId, zoneId) → userId，不存在则建号建用户。
     *
     * @return userId
     */
    long resolveOrCreateUser(long accountId, int zoneId);
}
