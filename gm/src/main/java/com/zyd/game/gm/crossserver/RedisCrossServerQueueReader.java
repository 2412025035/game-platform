package com.zyd.game.gm.crossserver;

import java.util.List;
import java.util.Objects;

import com.zyd.game.misc.match.RedisMatchQueueStore;
import com.zyd.game.redis.RedisNode;

/**
 * {@link CrossServerQueueReader} 的 Redis 实现。
 *
 * <p><b>只读</b>：只调用 {@link RedisNode#scanKeys} / {@code zcard} / {@code zrange}，
 * 不发任何写命令。扫描用 {@code SCAN} 游标而不是 {@code KEYS}，避免管理端查询阻塞线上 Redis。
 */
public final class RedisCrossServerQueueReader implements CrossServerQueueReader {

    private static final String QUEUE_KEY_PATTERN = RedisMatchQueueStore.NAMESPACE + ":*";

    private final RedisNode node;

    public RedisCrossServerQueueReader(RedisNode node) {
        this.node = Objects.requireNonNull(node, "node");
    }

    @Override
    public List<String> scanQueueKeys(int limit) {
        if (limit <= 0) {
            return List.of();
        }
        List<String> keys = node.scanKeys(QUEUE_KEY_PATTERN, limit);
        return keys == null ? List.of() : keys;
    }

    @Override
    public long queueSize(String key) {
        Long size = node.zcard(key);
        return size == null ? 0L : size;
    }

    @Override
    public List<String> members(String key, int limit) {
        if (limit <= 0) {
            return List.of();
        }
        List<String> members = node.zrange(key, 0, limit - 1);
        return members == null ? List.of() : members;
    }
}
