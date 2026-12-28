package com.zyd.game.gameserver.user.job;

import java.util.Optional;

/**
 * 会话 token 对应的事实：{@code st_{token}} 的值。
 *
 * <p><b>格式是跨进程契约</b>：登录网关（{@code loginserver} 的 {@code RedisSessionStore}）写入，
 * 游戏服（本模块）读取。字段顺序 {@code userId|accountId|ip|zoneId|createTimeMs} 两边逐字节一致，
 * 改动任何一段都必须同时改两边与 {@code archive/plans/done/login-gateway-plan.md} 的记录。
 *
 * <p><b>为什么解析失败返回空而不是抛</b>：这是玩家带来的 token 的查询结果，格式非法
 * 只说明「这不是一个有效会话」，应该走登录失败（{@code SESSION_WRONG}）而不是让登录链路异常。
 *
 * @param userId       用户 id
 * @param accountId    账号 id
 * @param ip           签发时的客户端 IP（仅记录，不用于拒绝登录）
 * @param zoneId       签发时选择的逻辑区服
 * @param createTimeMs 签发时刻（毫秒）；有效期由 Redis TTL 强制，不再按它做二次判断
 */
public record SessionTokenRecord(long userId, long accountId, String ip, int zoneId, long createTimeMs) {

    private static final String SEPARATOR = "|";
    private static final int FIELD_COUNT = 5;

    /**
     * 解析 {@code st_{token}} 的值。
     *
     * @param raw Redis 里的原始值；{@code null} / 空白 / 段数不对 / 数字非法 → 空
     */
    public static Optional<SessionTokenRecord> parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        String[] parts = raw.split("\\" + SEPARATOR, -1);
        if (parts.length != FIELD_COUNT) {
            return Optional.empty();
        }
        try {
            long userId = Long.parseLong(parts[0]);
            long accountId = Long.parseLong(parts[1]);
            int zoneId = Integer.parseInt(parts[3]);
            long createTimeMs = Long.parseLong(parts[4]);
            if (userId <= 0) {
                // 0 / 负数不可能是合法用户：宁可判会话无效，也不能让「0 号用户」进登录流程。
                return Optional.empty();
            }
            return Optional.of(new SessionTokenRecord(userId, accountId, parts[2], zoneId, createTimeMs));
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
    }
}
