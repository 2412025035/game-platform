package com.zyd.game.misc.match;

import java.util.ArrayList;
import java.util.List;

import com.zyd.game.misc.key.RedisNames;
import com.zyd.game.redis.RedisNode;

/**
 * {@link MatchQueueStore} 的 Redis ZSET 实现。
 *
 * <p><b>key 形状</b>：{@code match:<roomType>:<bucket>}；score = 入队时间；
 * member = {@code userId|zoneId|rating|enqueuedAtMs|roomType}（紧凑编码，无 JSON 依赖）。
 * 这样一次 ZRANGE 就能拿到凑桌所需的全部字段。
 *
 * <p><b>幂等入队</b>：同一 userId 只能有一条意图。member 含 userId 前缀，重复入队会产生两条 member，
 * 所以 {@link #enqueue} 会先扫出该 userId 的旧 member 并 ZREM，再 ZADD 新 member。
 * 这不是单条原子操作；命令入口负责在玩家单次匹配请求内串行调用它（同一用户的会话 lane 已保证串行）。
 *
 * <p><b>跨进程竞争</b>：多个匹配器同时快照同一桶时可能都选中同一批玩家。当前部署下
 * 凑桌裁决固定在单个匹配器 actor 上串行，不会发生竞争；多 matcher 部署前需要把
 * 「ZRANGE + ZREM」改为 Lua 原子脚本（后续加固项，见规划 P5）。
 */
public final class RedisMatchQueueStore implements MatchQueueStore {

    /** 匹配队列的逻辑库名（与 RedisNames 既有六段并列，专门登记在这里避免散落字面量）。 */
    public static final String NAMESPACE = "match";

    private static final String DELIMITER = "\\|";

    private final RedisNode node;

    public RedisMatchQueueStore(RedisNode node) {
        this.node = java.util.Objects.requireNonNull(node, "node");
    }

    @Override
    public void enqueue(MatchIntent intent) {
        if (intent == null || intent.roomType() == null || intent.userId() <= 0) {
            throw new IllegalArgumentException("无效匹配意图：" + intent);
        }
        String key = key(intent.roomType(), bucket(intent.rating()));
        // 去掉同一玩家的旧意图：member 的第一个字段就是 userId。
        List<String> existing = node.zrange(key, 0, -1);
        if (existing != null) {
            List<String> stale = new ArrayList<>();
            for (String raw : existing) {
                StoredMatchIntent parsed = decode(raw);
                if (parsed != null && parsed.userId() == intent.userId()) {
                    stale.add(raw);
                }
            }
            if (!stale.isEmpty()) {
                node.zrem(key, stale.toArray(String[]::new));
            }
        }
        node.zadd(key, (double) intent.enqueuedAtMs(), encode(intent));
    }

    @Override
    public void cancel(String roomType, int ratingBucket, long userId) {
        String key = key(roomType, ratingBucket);
        List<String> existing = node.zrange(key, 0, -1);
        if (existing == null || existing.isEmpty()) {
            return;
        }
        List<String> doomed = new ArrayList<>();
        for (String raw : existing) {
            StoredMatchIntent parsed = decode(raw);
            if (parsed != null && parsed.userId() == userId) {
                doomed.add(raw);
            }
        }
        if (!doomed.isEmpty()) {
            node.zrem(key, doomed.toArray(String[]::new));
        }
    }

    @Override
    public List<StoredMatchIntent> snapshot(String roomType, int ratingBucket, int limit) {
        if (limit <= 0) {
            return List.of();
        }
        List<String> members = node.zrange(key(roomType, ratingBucket), 0, limit - 1);
        if (members == null || members.isEmpty()) {
            return List.of();
        }
        List<StoredMatchIntent> out = new ArrayList<>(members.size());
        for (String raw : members) {
            StoredMatchIntent parsed = decode(raw);
            if (parsed != null) {
                out.add(parsed);
            }
        }
        return out;
    }

    @Override
    public int removeAll(String roomType, int ratingBucket, List<Long> userIds) {
        if (userIds == null || userIds.isEmpty()) {
            return 0;
        }
        String key = key(roomType, ratingBucket);
        List<String> existing = node.zrange(key, 0, -1);
        if (existing == null || existing.isEmpty()) {
            return 0;
        }
        List<String> doomed = new ArrayList<>();
        for (String raw : existing) {
            StoredMatchIntent parsed = decode(raw);
            if (parsed != null && userIds.contains(parsed.userId())) {
                doomed.add(raw);
            }
        }
        if (doomed.isEmpty()) {
            return 0;
        }
        Long removed = node.zrem(key, doomed.toArray(String[]::new));
        return removed == null ? 0 : removed.intValue();
    }

    /** 评分区间宽度：bucket = rating / 300（向下取整；允许负评分）。 */
    public static int bucket(int rating) {
        return Math.floorDiv(rating, Matchmaker.DEFAULT_RATING_WINDOW);
    }

    static String key(String roomType, int ratingBucket) {
        if (roomType == null || roomType.isEmpty() || roomType.indexOf(':') >= 0) {
            throw new IllegalArgumentException("房型 id 非法：" + roomType);
        }
        return RedisNames.MATCH + ":" + roomType + ":" + ratingBucket;
    }

    static String encode(MatchIntent intent) {
        // 五段：userId|zoneId|rating|enqueuedAtMs|roomType（key 也有 roomType，这里重复一份让快照自描述）。
        return intent.userId() + "|" + intent.zoneId() + "|" + intent.rating() + "|"
                + intent.enqueuedAtMs() + "|" + intent.roomType();
    }

    static StoredMatchIntent decode(String raw) {
        if (raw == null) {
            return null;
        }
        String[] parts = raw.split(DELIMITER, -1);
        if (parts.length != 5) {
            return null;
        }
        try {
            long userId = Long.parseLong(parts[0]);
            int zoneId = Integer.parseInt(parts[1]);
            int rating = Integer.parseInt(parts[2]);
            long at = Long.parseLong(parts[3]);
            return new SimpleStoredIntent(userId, zoneId, rating, at, parts[4]);
        } catch (NumberFormatException e) {
            return null; // 脏 member：跳过，与 risk 的脏值处理同一口径
        }
    }

    private record SimpleStoredIntent(long userId, int zoneId, int rating, long enqueuedAtMs, String roomType)
            implements StoredMatchIntent {
    }
}
