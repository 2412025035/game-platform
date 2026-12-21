package com.zyd.game.loginserver.risk;

import com.zyd.game.redis.RedisNode;

/**
 * 读 GM 审核台下发的<b>登录拒绝镜像</b>（{@code rs:deny:<type>:<id>}）。
 *
 * <p>权威在 GM 管理库（{@code platform_gm.risk_login_deny}，带操作员与审计），
 * 这里只读镜像：值是该实体最晚的截止毫秒，键的 TTL 就是剩余寿命。
 *
 * <p><b>fail-open</b>：Redis 不可达时放行并返回「没有拒绝」——
 * 与限流、设备档案同一约定：存储抖动不能把所有人挡在门外。
 * 真正的封禁还有 GM 侧的账号状态兜底，镜像只是让拒绝更快生效。
 *
 * <p><b>并发</b>：{@link RedisNode} 线程安全，本类无状态。
 */
public final class LoginDenyReader {

    /** 键前缀：唯一来源在共享模块 {@link com.zyd.game.risk.RiskDenyKeys}（GM 写、这里读）。 */
    public static final String KEY_PREFIX = com.zyd.game.risk.RiskDenyKeys.PREFIX;

    private final RedisNode redis;

    public LoginDenyReader(RedisNode redis) {
        this.redis = redis;
    }

    /**
     * 查一个实体是否被拒绝。
     *
     * @param type 实体类型短码（{@code a/d/i/u}）
     * @param id   实体 id
     * @return 截止毫秒；{@code 0} = 没有拒绝（含读取失败）
     */
    public long deniedUntilMs(String type, String id) {
        if (redis == null || type == null || id == null || id.isBlank()) {
            return 0L;
        }
        try {
            String value = redis.get(KEY_PREFIX + type + ":" + id);
            return value == null ? 0L : parse(value);
        } catch (RuntimeException e) {
            // fail-open：见类注释。
            return 0L;
        }
    }

    private static long parse(String value) {
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            // 值损坏等同于没有拒绝：不能因为一个脏值挡住所有人。
            return 0L;
        }
    }
}
