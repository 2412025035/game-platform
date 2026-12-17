package com.zyd.game.loginserver.device;

/**
 * <b>设备档案端口</b>：记录「设备-账号」关联并返回累计数量。
 *
 * <p>实现必须是跨实例共享的（多节点登录网关要看到同一份档案），且只在登录这种低频路径上调用。
 *
 * <h2>失败语义</h2>
 * 存储不可用抛运行时异常；由调用方决定（登录入口选择 fail-open：档案是旁路数据，
 * 不能因为 Redis 抖动让玩家登不进来）。
 */
public interface DeviceRegistry {

    /**
     * 记录一次 {@code (device, account)} 关联。
     *
     * @param deviceId  设备 id（非空）
     * @param accountId 账号 id（正数）
     * @param ttlSeconds 档案保留时间（秒）
     * @return 本次是否是该关联<b>第一次</b>出现
     */
    boolean markPair(String deviceId, long accountId, int ttlSeconds);

    /**
     * 自增一个计数键（首次自增时设置过期）。
     *
     * @param counterKey 计数键（实现负责加前缀）
     * @param ttlSeconds 过期时间
     * @return 自增后的值
     */
    long increment(String counterKey, int ttlSeconds);

    /**
     * 读一个计数键的当前值。
     *
     * @param counterKey 计数键（实现负责加前缀）
     * @return 当前值；键不存在/已过期返回 {@code 0}
     */
    long currentCount(String counterKey);
}
