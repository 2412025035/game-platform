package com.zyd.game.gm.risk;

/**
 * <b>风控实体类型</b>：审核、处置、白名单、登录拒绝共用一套短码。
 *
 * <p>与 {@code risk-unified-entry-plan-2026-12-17.md} §4 的键规范一致
 * （{@code a}=accountId、{@code d}=deviceId、{@code i}=ip、{@code u}=userId），
 * 这样 GM 库里的行与 Redis 里的键说的是同一件事，排查时不需要再做翻译。
 */
public enum EntityType {

    /** 账号：封禁、支付、设备关联、会话都挂在它上面。 */
    ACCOUNT("a"),

    /** 设备指纹：一台设备多个号是刷号的核心证据。 */
    DEVICE("d"),

    /** IP 地址：只作旁证，网吧 / NAT 会误伤。 */
    IP("i"),

    /** 玩家角色：行为与资产的维度。 */
    USER("u");

    private final String code;

    EntityType(String code) {
        this.code = code;
    }

    /** 库里存的短码。 */
    public String code() {
        return code;
    }

    /** 短码 → 类型；未知码直接拒绝（脏数据不能被当成某个默认类型）。 */
    public static EntityType fromCode(String code) {
        if (code != null) {
            for (EntityType type : values()) {
                if (type.code.equals(code)) {
                    return type;
                }
            }
        }
        throw new IllegalArgumentException("未知的实体类型：" + code + "（可选 a/d/i/u）");
    }

    /**
     * 校验并规范化实体 id。
     *
     * <p>账号 / 玩家 / IP 以外的实体（设备指纹）是十六进制串，所以这里只做通用约束：
     * 非空、不超过列宽、不含控制字符。类型特有格式（如账号必须是正整数）由调用方判断。
     */
    public String normalizeId(String id) {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException(this + " 的实体 id 不能为空");
        }
        String trimmed = id.trim();
        if (trimmed.length() > 64) {
            throw new IllegalArgumentException("实体 id 过长（最多 64）：" + trimmed.length());
        }
        for (int i = 0; i < trimmed.length(); i++) {
            if (Character.isISOControl(trimmed.charAt(i))) {
                throw new IllegalArgumentException("实体 id 含控制字符");
            }
        }
        return trimmed;
    }
}
