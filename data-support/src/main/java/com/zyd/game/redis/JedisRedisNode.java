package com.zyd.game.redis;

import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisPool;

/**
 * {@link RedisNode} 的 Jedis 实现：<b>一个节点 = 一个单实例连接池</b>。
 *
 * <p><b>为什么是单实例池而不是分片</b>：资源库 {@code RedisSource} 里每个节点只有一个
 * {@code host:port}（基线与本机覆盖脚本都是单实例），分片在主从读关闭时本来就不生效。
 * 若配置里出现多地址，消费方的加载器会启动期失败 —— 悄悄只连第一个会让键落到
 * 别的分片、读不到旧数据，而从外部完全看不出来。
 *
 * <p><b>2026-11-30 起用 {@link JedisPool}（jedis 5.x）</b>：2.7.2 时代为了拿到「读超时」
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
