package com.zyd.game.redis;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import redis.clients.jedis.Jedis;
import redis.clients.jedis.ShardedJedis;
import redis.clients.jedis.ShardedJedisPool;

/**
 * {@link RedisNode} 的 Jedis 实现：<b>一个节点 = 一个单分片连接池</b>
 * （{@link ShardedJedisPool} 里只放一个 shard）。
 *
 * <p><b>为什么用 {@link ShardedJedisPool} 而不是 {@link redis.clients.jedis.JedisPool}</b>：
 * jedis 2.7.2 的 {@code JedisPool} 没有「读超时（soTimeout）」参数 —— 它只能用
 * {@code Protocol.DEFAULT_TIMEOUT}（2000ms），而资源库配的是 {@code SoTimeout}（基线 4000ms）。
 * 用 {@code JedisPool} 等于把读超时悄悄改成 2 秒：Redis 慢一点就从「成功」变成「超时」，
 * 而从配置上看不出来。{@link ShardedJedisPool} + 单个 {@code JedisShardInfo} 能原样带上
 * 连接超时与读超时，且与替换前的实现（{@code KuShardedJedis extends ShardedJedis}）是同一套语义。
 * 单 shard 时一致性哈希恒落到同一个实例，所以键的落点与替换前完全一致。
 *
 *
 * <p><b>为什么是单实例池而不是分片</b>：资源库 {@code RedisSource} 里每个节点只有一个
 * {@code host:port}（基线与本机覆盖脚本都是单实例），分片在主从读关闭时本来就不生效。
 * 若配置里出现多地址，消费方的加载器会启动期失败 —— 悄悄只连第一个会让键落到
 * 别的分片、读不到旧数据，而从外部完全看不出来。
 *
 * <p><b>并发</b>：{@link JedisPool} 线程安全；本类只有一个 {@code closed} 标记。
 *
 * <p><b>连接归属</b>：每条命令 {@code getResource()} 借、用完归还（{@code Jedis} 实现了
 * {@link java.io.Closeable}，所以用 try-with-resources）。<b>不要</b>把 {@link Jedis} 泄漏到本类之外。
 */
final class JedisRedisNode implements RedisNode {

    private final String name;
    private final ShardedJedisPool pool;
    private final AtomicBoolean closed = new AtomicBoolean(false);

    JedisRedisNode(String name, ShardedJedisPool pool) {
        this.name = name;
        this.pool = pool;
    }

    @Override
    public String get(String key) {
        try (ShardedJedis jedis = borrow()) {
            return jedis.get(key);
        }
    }

    @Override
    public String set(String key, String value) {
        try (ShardedJedis jedis = borrow()) {
            return jedis.set(key, value);
        }
    }

    @Override
    public Long del(String key) {
        try (ShardedJedis jedis = borrow()) {
            return jedis.del(key);
        }
    }

    @Override
    public Long incr(String key) {
        try (ShardedJedis jedis = borrow()) {
            return jedis.incr(key);
        }
    }

    @Override
    public Long expire(String key, int seconds) {
        try (ShardedJedis jedis = borrow()) {
            return jedis.expire(key, seconds);
        }
    }

    @Override
    public String mset(Map<String, String> keyValues) {
        if (keyValues == null || keyValues.isEmpty()) {
            // 空 Map 拼出来是 MSET 无参数，Redis 回的是语法错误 —— 在本地就拦掉，报错点更近。
            throw new IllegalArgumentException("<JedisRedisNode> mset 不接受空 Map：node=" + name);
        }
        try (ShardedJedis jedis = borrow()) {
            // 按 shard 分组：单 shard 时就是一次 MSET；多 shard 时每片一次（与替换前实现同语义）。
            Map<Jedis, List<String>> grouped = new HashMap<>(keyValues.size());
            for (Map.Entry<String, String> entry : keyValues.entrySet()) {
                Jedis shard = jedis.getShard(entry.getKey());
                List<String> flat = grouped.get(shard);
                if (flat == null) {
                    flat = new ArrayList<>(keyValues.size() * 2);
                    grouped.put(shard, flat);
                }
                flat.add(entry.getKey());
                flat.add(entry.getValue());
            }
            String result = "fail";
            for (Map.Entry<Jedis, List<String>> entry : grouped.entrySet()) {
                List<String> flat = entry.getValue();
                result = entry.getKey().mset(flat.toArray(new String[flat.size()]));
            }
            return result;
        }
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            pool.close();
        }
    }

    private ShardedJedis borrow() {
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
