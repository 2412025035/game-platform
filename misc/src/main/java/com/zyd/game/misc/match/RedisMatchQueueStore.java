package com.zyd.game.misc.match;

import java.util.ArrayList;
import java.util.List;

import com.zyd.game.misc.key.RedisNames;
import com.zyd.game.redis.RedisNode;

/**
 * {@link MatchQueueStore} 的 Redis ZSET 实现。
 *
 * <p><b>key 形状</b>：{@code match:<roomType>:<bucket>}（不分组）或
 * {@code match:<scope>:<roomType>:<bucket>}（按组隔离，如 {@code match:g0:doudizhu:0}）；
 * score = 入队时间；member = {@code userId|zoneId|rating|enqueuedAtMs|roomType}（紧凑编码，无 JSON 依赖）。
 * 一次 ZRANGE 就能拿到凑桌所需的全部字段。
 *
 * <p><b>原子操作（A6-1）</b>：
 * <ul>
 *   <li>入队去重：{@code zaddReplacingPrefix}（Lua：删 {@code userId|} 前缀旧成员 + ZADD + 刷新键 TTL）；</li>
 *   <li>取消：{@code zremByPrefix}（Lua：按前缀删除）；</li>
 *   <li>领取一桌：{@code zremIfAllPresent}（Lua：成员全部存在才一起删）。</li>
 * </ul>
 * 这三条都是「ZSET 中前缀 / 成员集合」的语义化原语，不向领域层暴露裸 {@code EVAL}。
 *
 * <p><b>空桶清理</b>：每次入队刷新键 TTL（{@link #QUEUE_TTL_SECONDS} 秒），
 * 换组或合服后旧组的键最多存活一个 TTL，不会留下永不过期的队列。
 *
 * <p><b>并发</b>：无状态；所有写操作在 Redis 侧原子执行。
 */
public final class RedisMatchQueueStore implements MatchQueueStore {

    /** 匹配队列的逻辑库名（与 RedisNames 既有六段并列，专门登记在这里避免散落字面量）。 */
    public static final String NAMESPACE = "match";

    /** 队列键的空闲存活时间（秒）：每次入队刷新；一个桶彻底没人后最多留这么久。 */
    public static final int QUEUE_TTL_SECONDS = 3_600;

    private final RedisNode node;

    public RedisMatchQueueStore(RedisNode node) {
        this.node = java.util.Objects.requireNonNull(node, "node");
    }

    @Override
    public void enqueue(String scope, MatchIntent intent) {
        if (intent == null || intent.roomType() == null || intent.userId() <= 0) {
            throw new IllegalArgumentException("无效匹配意图：" + intent);
        }
        String key = key(scope, intent.roomType(), bucket(intent.rating()));
        node.zaddReplacingPrefix(key, intent.userId() + "|", (double) intent.enqueuedAtMs(),
                encode(intent), QUEUE_TTL_SECONDS);
    }

    @Override
    public void cancel(String scope, String roomType, int ratingBucket, long userId) {
        node.zremByPrefix(key(scope, roomType, ratingBucket), userId + "|");
    }

    @Override
    public List<StoredMatchIntent> snapshot(String scope, String roomType, int ratingBucket, int limit) {
        if (limit <= 0) {
            return List.of();
        }
        List<String> members = node.zrange(key(scope, roomType, ratingBucket), 0, limit - 1);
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
    public boolean claim(String scope, String roomType, int ratingBucket, List<? extends MatchIntent> table) {
        if (table == null || table.isEmpty()) {
            return false;
        }
        String[] members = new String[table.size()];
        for (int i = 0; i < table.size(); i++) {
            members[i] = encode(table.get(i));
        }
        return node.zremIfAllPresent(key(scope, roomType, ratingBucket), members);
    }

    /** 评分区间宽度：bucket = rating / 300（向下取整；允许负评分）。 */
    public static int bucket(int rating) {
        return Math.floorDiv(rating, Matchmaker.DEFAULT_RATING_WINDOW);
    }

    /** 不分组口径（{@code match:<roomType>:<bucket>}）：兼容旧调用与单测断言。 */
    static String key(String roomType, int ratingBucket) {
        return key("", roomType, ratingBucket);
    }

    /** 队列键：不分组 {@code match:<roomType>:<bucket>}；分组 {@code match:<scope>:<roomType>:<bucket>}。 */
    public static String key(String scope, String roomType, int ratingBucket) {
        if (roomType == null || roomType.isEmpty() || roomType.indexOf(':') >= 0) {
            throw new IllegalArgumentException("房型 id 非法：" + roomType);
        }
        String base = RedisNames.MATCH + ":" + roomType + ":" + ratingBucket;
        if (scope == null || scope.isEmpty()) {
            return base;
        }
        if (scope.indexOf(':') >= 0) {
            throw new IllegalArgumentException("队列作用域非法（不能含冒号）：" + scope);
        }
        return RedisNames.MATCH + ":" + scope + ":" + roomType + ":" + ratingBucket;
    }

    static String encode(MatchIntent intent) {
        // 五段：userId|zoneId|rating|enqueuedAtMs|roomType（key 也有 roomType，这里重复一份让快照自描述）。
        return intent.userId() + "|" + intent.zoneId() + "|" + intent.rating() + "|"
                + intent.enqueuedAtMs() + "|" + intent.roomType();
    }

    /**
     * 解析一个队列成员的紧凑编码（{@code userId|zoneId|rating|enqueuedAtMs|roomType}）。
     *
     * <p>对格式不符 / 数字非法返回 {@code null}（调用方跳过脏 member）；该口径对 GM 只读查询同样适用。
     */
    public static StoredMatchIntent decode(String raw) {
        if (raw == null) {
            return null;
        }
        String[] parts = raw.split("\\|", -1);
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
