package com.zyd.game.loginserver.device;

import java.util.Objects;

import com.zyd.game.redis.RedisNode;

/**
 * 基于会话 Redis 的 {@link DeviceRegistry}。
 *
 * <h2>键结构</h2>
 * <ul>
 *   <li>{@code rd:pair:<deviceId>:<accountId>}：一条「设备-账号」关联（值 {@code 1}），带 TTL。</li>
 *   <li>{@code rd:acct:<deviceId>}：该设备累计关联的账号数（计数器）。</li>
 * </ul>
 *
 * <h2>为什么不用 risk_device 表</h2>
 * 登录网关的架构边界是「不直接读写账号/用户分片库」（见 {@code AccountService}），
 * 而设备档案是登录期的旁路数据，不需要事务与长期归档。放 Redis 与限流计数同一处，
 * 多实例天然共享；需要长期分析时再由离线任务从 Redis 或信号日志导出。
 *
 * <h2>失败语义</h2>
 * 与 {@code RedisNode} 一致：异常向上抛，由登录入口决定 fail-open。
 */
public final class RedisDeviceRegistry implements DeviceRegistry {

    /** 关联键前缀。 */
    public static final String PAIR_PREFIX = "rd:pair:";

    /** 设备维度的账号计数前缀。 */
    public static final String ACCOUNT_COUNT_PREFIX = "rd:acct:";

    private final RedisNode redis;

    public RedisDeviceRegistry(RedisNode redis) {
        this.redis = Objects.requireNonNull(redis, "redis");
    }

    @Override
    public boolean markPair(String deviceId, long accountId, int ttlSeconds) {
        Objects.requireNonNull(deviceId, "deviceId");
        if (ttlSeconds <= 0) {
            throw new IllegalArgumentException("ttlSeconds 必须为正：" + ttlSeconds);
        }
        String key = PAIR_PREFIX + deviceId + ":" + accountId;
        // SETNX 语义：compareAndSet(expected=null) 只在键不存在时成功。
        return redis.compareAndSet(key, null, "1", ttlSeconds);
    }

    @Override
    public long increment(String counterKey, int ttlSeconds) {
        Objects.requireNonNull(counterKey, "counterKey");
        if (ttlSeconds <= 0) {
            throw new IllegalArgumentException("ttlSeconds 必须为正：" + ttlSeconds);
        }
        Long value = redis.incr(counterKey);
        if (value == null) {
            throw new IllegalStateException("Redis INCR 返回 null：" + counterKey);
        }
        if (value == 1L) {
            redis.expire(counterKey, ttlSeconds);
        }
        return value;
    }

    @Override
    public long currentCount(String counterKey) {
        Objects.requireNonNull(counterKey, "counterKey");
        String raw = redis.get(counterKey);
        if (raw == null) {
            return 0L;
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            // 键被别的用途占用了：按 0 处理，不把脏数据当账号数。
            return 0L;
        }
    }
}
