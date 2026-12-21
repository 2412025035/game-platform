package com.zyd.game.gm.risk;

import java.util.List;

import com.zyd.game.redis.RedisNode;

/**
 * {@link RiskDenyMirror} 的 Redis 实现（{@code SETEX} / {@code DEL} 两种命令）。
 *
 * <p><b>TTL 取剩余秒数</b>：键的寿命就是拒绝的剩余寿命，过期自动消失，
 * 不需要任何清理任务；最晚截止时刻作为值保存，供诊断与页面显示。
 *
 * <p><b>并发</b>：{@link RedisNode} 线程安全，本类无状态。
 */
public final class RedisRiskDenyMirror implements RiskDenyMirror {

    private final RedisNode redis;

    private final java.util.function.LongSupplier clock;

    public RedisRiskDenyMirror(RedisNode redis, java.util.function.LongSupplier clock) {
        if (redis == null) {
            throw new IllegalArgumentException("redis 不能为 null");
        }
        this.redis = redis;
        this.clock = clock == null ? System::currentTimeMillis : clock;
    }

    @Override
    public void refresh(EntityType type, String id, List<RiskLoginDeny> entries) {
        String key = RiskDenyMirror.key(type, id);
        long now = clock.getAsLong();
        long latest = 0L;
        if (entries != null) {
            for (RiskLoginDeny entry : entries) {
                if (entry.activeAt(now) && entry.untilMs() > latest) {
                    latest = entry.untilMs();
                }
            }
        }
        if (latest <= now) {
            // 没有生效中的拒绝了：删键，而不是写一个很快过期的值。
            redis.del(key);
            return;
        }
        long remainingMs = latest - now;
        // 向上取整到秒：少算 1 秒会让拒绝提前消失，宁可多留 1 秒。
        int ttlSeconds = (int) Math.max(1L, (remainingMs + 999L) / 1000L);
        redis.setex(key, Long.toString(latest), ttlSeconds);
    }

    @Override
    public String read(EntityType type, String id) {
        return redis.get(RiskDenyMirror.key(type, id));
    }
}
