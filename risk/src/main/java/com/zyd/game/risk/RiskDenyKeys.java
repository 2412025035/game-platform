package com.zyd.game.risk;

/**
 * <b>登录拒绝镜像的键规范</b>：GM 审核台写、登录服与游戏服读。
 *
 * <p>{@code rs:deny:<type>:<id>} → 值是该实体最晚的截止毫秒，键的 TTL 就是剩余寿命。
 * 权威在 GM 管理库（{@code platform_gm.risk_login_deny}，带操作员与审计），镜像只是运行期投影。
 *
 * <p>为什么集中在这里：写入方（GM）与读取方（登录服 / 游戏服）是三个进程、三个模块，
 * 键名只能有一份定义，否则一边改名另一边会静默读不到（读不到 = 放行，是最危险的失败方式）。
 */
public final class RiskDenyKeys {

    /** 键前缀：完整键为 {@code rs:deny:<type>:<id>}。 */
    public static final String PREFIX = "rs:deny:";

    private RiskDenyKeys() {
    }

    /**
     * 一个实体的完整拒绝键。
     *
     * @param type 实体类型短码（{@code a}/{@code d}/{@code i}/{@code u}）
     * @param id   实体 id
     */
    public static String key(String type, String id) {
        if (type == null || type.isBlank() || id == null || id.isBlank()) {
            throw new IllegalArgumentException("type / id 不能为空");
        }
        return PREFIX + type + ":" + id;
    }
}
