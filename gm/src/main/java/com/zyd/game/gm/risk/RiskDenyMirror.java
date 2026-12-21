package com.zyd.game.gm.risk;

import java.util.List;

/**
 * 登录拒绝的 <b>Redis 镜像</b>：GM 写、loginserver 读。
 *
 * <p><b>为什么是镜像而不是让登录服查 GM 库</b>：登录网关是全服流量的人口，
 * 已经依赖会话 Redis；让它再持有管理库凭据等于把 GM 的权限面扩到登录路径。
 * 权威在 {@code platform_gm.risk_login_deny}（有审计与操作员），镜像只是它的运行期投影。
 *
 * <p><b>键格式</b>（与 risk-unified-entry-plan §4 一致）：
 * {@code rs:deny:<type>:<id>} → 值是该实体最晚的截止毫秒，TTL = 剩余寿命。
 * 键消失即表示「没有生效中的拒绝」。
 *
 * <p><b>写失败不说谎</b>：GM 先写库（权威），再刷新镜像；镜像刷新失败要抛给调用方，
 * 由页面提示「库里已生效、运行期可能延迟」。
 *
 * <p><b>并发</b>：实现必须线程安全。
 */
public interface RiskDenyMirror {

    /** 镜像键前缀（统一在这里，登录服读的是同一个常量）。 */
    String KEY_PREFIX = "rs:deny:";

    /** 一个实体的镜像键。 */
    static String key(EntityType type, String id) {
        return KEY_PREFIX + type.code() + ":" + id;
    }

    /**
     * 刷新一个实体的镜像：写最晚的截止时刻（没有生效中的拒绝时删除键）。
     *
     * @param type    实体类型
     * @param id      实体 id
     * @param entries 该实体当前生效中的拒绝（可为空）
     */
    void refresh(EntityType type, String id, List<RiskLoginDeny> entries);

    /** 读一个实体的镜像（诊断 / 页面用）；没有返回 {@code null}。 */
    String read(EntityType type, String id);
}
