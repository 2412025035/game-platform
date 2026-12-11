package com.zyd.game.loginserver.location;

import java.util.Map;
import java.util.Objects;

import com.zyd.game.redis.RedisNode;

/**
 * 把登录位置写进会话 Redis：{@code sloc_{userId}} 与 {@code sploc_{userId}}，<b>值相同</b>。
 *
 * <p><b>为什么两个键都写</b>：游戏服的登录判定会读 {@code sploc_}（上一次位置），
 * 只写一个会让换机 / 断线重连判定失效（见 mainserver 的 {@code SessionHelper} 注释）。
 *
 * <p><b>为什么失败直接抛</b>：外部实现的注释是「不能捕获！保存必须成功」。
 * 写不进去却回「登录成功」，玩家会进入一个位置未知的状态。
 */
public final class SessionLocationWriter {

    /** 与 mainserver 的 {@code RedisKeys.SessionNode} 逐字节一致（本模块不依赖 mainserver）。 */
    private static final String SESSION_LOCATION_PREFIX = "sloc_%s";
    private static final String SESSION_PRE_LOCATION_PREFIX = "sploc_%s";

    private final RedisNode redis;

    public SessionLocationWriter(RedisNode redis) {
        this.redis = Objects.requireNonNull(redis, "redis");
    }

    /**
     * 写入位置。
     *
     * @param userId   用户 id
     * @param location 位置值
     */
    public void write(long userId, SessionLocation location) {
        Objects.requireNonNull(location, "location");
        String value = location.redisValue();
        redis.mset(Map.of(
                String.format(SESSION_LOCATION_PREFIX, userId), value,
                String.format(SESSION_PRE_LOCATION_PREFIX, userId), value));
    }

    /** 删除当前位置（登出 / 踢人时）。 */
    public void clear(long userId) {
        redis.del(String.format(SESSION_LOCATION_PREFIX, userId));
    }
}
