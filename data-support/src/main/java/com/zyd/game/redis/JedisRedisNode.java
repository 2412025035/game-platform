package com.zyd.game.redis;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisPool;
import redis.clients.jedis.params.ScanParams;
import redis.clients.jedis.resps.ScanResult;

/**
 * {@link RedisNode} 的 Jedis 实现：<b>一个节点 = 一个单实例连接池</b>。
 *
 * <p><b>为什么是单实例池而不是分片</b>：资源库 {@code RedisSource} 里每个节点只有一个
 * {@code host:port}（基线与本机覆盖脚本都是单实例），分片在主从读关闭时本来就不生效。
 * 若配置里出现多地址，消费方的加载器会启动期失败 —— 悄悄只连第一个会让键落到
 * 别的分片、读不到旧数据，而从外部完全看不出来。
 *
 * <p><b>2026-11-30 起用 {@link JedisPool}（jedis 5.x，2026-12-25 起为 8.0.2）</b>：2.7.2 时代为了拿到「读超时」
 * 用过单分片 {@code ShardedJedisPool}，而 5.x 把 {@code ShardedJedis} / {@code JedisShardInfo}
 * 整套删除了。现在连接超时与读超时都由 {@code DefaultJedisClientConfig} 显式指定
 * （见 {@link RedisManager} 的建池处），<b>超时语义与替换前一致</b>，
 * 不依赖 {@code Protocol.DEFAULT_TIMEOUT} 那类隐藏默认值。
 *
 * <p><b>并发</b>：{@link JedisPool} 线程安全；本类只有一个 {@code closed} 标记。
 *
 * <p><b>连接归属</b>：每条命令 {@code getResource()} 借、用完归还（{@link Jedis} 实现了
 * {@link java.io.Closeable}，所以用 try-with-resources）。<b>不要</b>把 {@link Jedis} 泄漏到本类之外。
 */
final class JedisRedisNode implements RedisNode {

    private final String name;
    private final JedisPool pool;
    private final AtomicBoolean closed = new AtomicBoolean(false);

    JedisRedisNode(String name, JedisPool pool) {
        this.name = name;
        this.pool = pool;
    }

    @Override
    public String get(String key) {
        try (Jedis jedis = borrow()) {
            return jedis.get(key);
        }
    }

    @Override
    public String set(String key, String value) {
        try (Jedis jedis = borrow()) {
            return jedis.set(key, value);
        }
    }

    @Override
    public String setex(String key, String value, int seconds) {
        if (seconds <= 0) {
            throw new IllegalArgumentException("TTL 必须为正（秒）：" + seconds);
        }
        try (Jedis jedis = borrow()) {
            return jedis.setex(key, seconds, value);
        }
    }

    @Override
    public String getDel(String key) {
        try (Jedis jedis = borrow()) {
            Object result = jedis.eval(
                    "local v=redis.call('GET',KEYS[1]); if v then redis.call('DEL',KEYS[1]) end; return v",
                    1, key);
            return result == null ? null : result.toString();
        }
    }

    @Override
    public boolean compareAndSet(String key, String expected, String newValue, int ttlSeconds) {
        if (ttlSeconds <= 0) {
            throw new IllegalArgumentException("TTL 必须为正（秒）：" + ttlSeconds);
        }
        // ARGV[1]=1 表示比较 expected；为 0 表示仅当键不存在。
        String script = "local v=redis.call('GET',KEYS[1]); "
                + "if ARGV[1]=='0' then if v then return 0 end "
                + "elseif v~=ARGV[2] then return 0 end; "
                + "redis.call('SET',KEYS[1],ARGV[3],'EX',ARGV[4]); return 1";
        try (Jedis jedis = borrow()) {
            Object result = jedis.eval(script, 1, key,
                    expected == null ? "0" : "1", expected == null ? "" : expected,
                    newValue, Integer.toString(ttlSeconds));
            return Long.valueOf(1L).equals(result);
        }
    }

    @Override
    public boolean compareAndDeleteBoth(String primaryKey, String secondaryKey, String expected) {
        String script = "if redis.call('GET',KEYS[1])~=ARGV[1] then return 0 end; "
                + "redis.call('DEL',KEYS[1],KEYS[2]); return 1";
        try (Jedis jedis = borrow()) {
            Object result = jedis.eval(script, 2, primaryKey, secondaryKey, expected);
            return Long.valueOf(1L).equals(result);
        }
    }

    @Override
    public Long del(String key) {
        try (Jedis jedis = borrow()) {
            return jedis.del(key);
        }
    }

    @Override
    public Long incr(String key) {
        try (Jedis jedis = borrow()) {
            return jedis.incr(key);
        }
    }

    @Override
    public Long expire(String key, int seconds) {
        try (Jedis jedis = borrow()) {
            return jedis.expire(key, seconds);
        }
    }

    /**
     * 一次性写多个键值。
     *
     * <p><b>为什么不再是「按 shard 分组」</b>：单实例池只有一个节点，{@code MSET} 一条命令即可。
     * 替换前之所以分组，是为了兼容 {@code ShardedJedis} 的多分片语义；现在已经没有分片，
     * 再分组只会让人以为「这里支持分片」。
     *
     * <p><b>顺序</b>：{@code MSET} 的参数是严格的 {@code key1 value1 key2 value2 …}，
     * 拼反了会把值写成键名、把键名写成值 —— 而那不会有任何报错，只会读到莫名其妙的数据。
     * 用例 {@code JedisRedisNodeTest} 的 mset 段守这条。
     *
     * @throws IllegalArgumentException 空 Map（{@code MSET} 不带参数在 Redis 侧是语法错误，
     *                                  在本地拦掉能让报错点更靠近调用方）
     */
    @Override
    public String mset(Map<String, String> keyValues) {
        if (keyValues == null || keyValues.isEmpty()) {
            throw new IllegalArgumentException("<JedisRedisNode> mset 不接受空 Map：node=" + name);
        }
        String[] flat = new String[keyValues.size() * 2];
        int index = 0;
        for (Map.Entry<String, String> entry : keyValues.entrySet()) {
            flat[index++] = entry.getKey();
            flat[index++] = entry.getValue();
        }
        try (Jedis jedis = borrow()) {
            return jedis.mset(flat);
        }
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            pool.close();
        }
    }

    @Override
    public List<String> scanKeys(String pattern, int limit) {
        if (pattern == null || pattern.isBlank()) {
            throw new IllegalArgumentException("<JedisRedisNode> scanKeys 需要非空 pattern");
        }
        if (limit <= 0) {
            return List.of();
        }
        ScanParams params = new ScanParams().match(pattern).count(Math.max(100, Math.min(limit, 1_000)));
        Set<String> keys = new LinkedHashSet<>();
        String cursor = ScanParams.SCAN_POINTER_START;
        try (Jedis jedis = borrow()) {
            do {
                ScanResult<String> result = jedis.scan(cursor, params);
                for (String key : result.getResult()) {
                    keys.add(key);
                    if (keys.size() >= limit) {
                        return List.copyOf(keys);
                    }
                }
                cursor = result.getCursor();
            } while (!ScanParams.SCAN_POINTER_START.equals(cursor));
        }
        return List.copyOf(keys);
    }

    @Override
    public Long zcard(String key) {
        try (Jedis jedis = borrow()) {
            return jedis.zcard(key);
        }
    }

    @Override
    public List<String> zrange(String key, int start, int stop) {
        try (Jedis jedis = borrow()) {
            return jedis.zrange(key, start, stop);
        }
    }

    @Override
    public Long zadd(String key, double score, String member) {
        try (Jedis jedis = borrow()) {
            return jedis.zadd(key, score, member);
        }
    }

    @Override
    public Long zrem(String key, String... members) {
        if (members == null || members.length == 0) {
            return 0L;
        }
        try (Jedis jedis = borrow()) {
            return jedis.zrem(key, members);
        }
    }

    @Override
    public boolean zremIfAllPresent(String key, String... members) {
        if (members == null || members.length == 0) {
            return false;
        }
        // 一次脚本内「全在才删」：输家（有成员已被别的匹配器领走）一个都不删，返回 0。
        String script = "for i=1,#ARGV do "
                + "if redis.call('ZSCORE', KEYS[1], ARGV[i]) == false then return 0 end end; "
                + "redis.call('ZREM', KEYS[1], unpack(ARGV)); return 1";
        String[] params = new String[members.length + 1];
        params[0] = key;
        System.arraycopy(members, 0, params, 1, members.length);
        try (Jedis jedis = borrow()) {
            Object result = jedis.eval(script, 1, params);
            return Long.valueOf(1L).equals(result);
        }
    }

    @Override
    public Long zremByPrefix(String key, String prefix) {
        if (prefix == null || prefix.isEmpty()) {
            return 0L;
        }
        String script = "local members = redis.call('ZRANGE', KEYS[1], 0, -1); "
                + "local prefix = ARGV[1]; local n = #prefix; local removed = 0; "
                + "for i=1,#members do "
                + "if string.sub(members[i], 1, n) == prefix then "
                + "removed = removed + redis.call('ZREM', KEYS[1], members[i]) end end; "
                + "return removed";
        try (Jedis jedis = borrow()) {
            Object result = jedis.eval(script, 1, key, prefix);
            return result instanceof Long value ? value : 0L;
        }
    }

    @Override
    public Long zaddReplacingPrefix(String key, String prefix, double score, String member, int ttlSeconds) {
        String script = "local members = redis.call('ZRANGE', KEYS[1], 0, -1); "
                + "local prefix = ARGV[1]; local n = #prefix; "
                + "for i=1,#members do "
                + "if string.sub(members[i], 1, n) == prefix then "
                + "redis.call('ZREM', KEYS[1], members[i]) end end; "
                + "redis.call('ZADD', KEYS[1], tonumber(ARGV[2]), ARGV[3]); "
                + "local ttl = tonumber(ARGV[4]); "
                + "if ttl and ttl > 0 then redis.call('EXPIRE', KEYS[1], ttl) end; return 1";
        try (Jedis jedis = borrow()) {
            Object result = jedis.eval(script, 1, key, prefix, Double.toString(score), member,
                    Integer.toString(ttlSeconds));
            return result instanceof Long value ? value : 0L;
        }
    }

    private Jedis borrow() {
        if (closed.get()) {
            throw new IllegalStateException("<JedisRedisNode> 节点已关闭，不能再发命令：node=" + name);
        }
        return pool.getResource();
    }

    @Override
    public String toString() {
        return "JedisRedisNode[" + name + " closed=" + closed.get() + ']';
    }
}
