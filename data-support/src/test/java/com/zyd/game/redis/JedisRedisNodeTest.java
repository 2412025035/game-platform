package com.zyd.game.redis;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.Assume;
import org.junit.Test;

import redis.clients.jedis.JedisPoolConfig;
import redis.clients.jedis.JedisShardInfo;
import redis.clients.jedis.ShardedJedisPool;

/**
 * {@link JedisRedisNode} 的<b>真实 Redis</b>往返用例：六条命令各跑一遍。
 *
 * <h2>怎么跑</h2>
 * 默认<b>跳过</b>（没有 Redis 的机器不能因此变红）。要跑就传本机 Redis 地址：
 * <pre>{@code
 * mvn -o -pl redis-support test -Dtest=JedisRedisNodeTest -Dplatform.redis.endpoint=127.0.0.1:6379
 * }</pre>
 *
 * <h2>为什么必须有这条</h2>
 * 替换外部 Redis 客户端模块时，最容易错的三处都<b>编译期看不出来</b>：
 * <ul>
 *   <li>{@code mset} 的键值拼接顺序（拼错就是写进别的键）；</li>
 *   <li>{@code incr} 与 {@code expire} 的返回值语义（{@code expire} 1 = 设置成功、0 = 键不存在）；</li>
 *   <li>连接超时 / 读超时是否真的生效（{@code JedisPool} 没有 soTimeout 参数，见 {@link JedisRedisNode} 的类注释）。</li>
 * </ul>
 * 用例只碰带 {@code __zyd_test__} 前缀的键，跑完删干净。
 *
 * <h2>敏感性（1:1）</h2>
 * 把 {@link JedisRedisNode#mset} 里 {@code flat.add(key); flat.add(value);} 的顺序颠倒 →
 * {@link #sixCommandsRoundTrip()} 在 mset 那段红。
 */
public class JedisRedisNodeTest {

    private static final String KEY_PREFIX = "__zyd_test__";

    @Test
    public void sixCommandsRoundTrip() {
        String endpoint = System.getProperty("platform.redis.endpoint");
        Assume.assumeTrue("没有 -Dplatform.redis.endpoint=host:port，跳过真实 Redis 用例", endpoint != null);
        int colon = endpoint.lastIndexOf(':');
        String host = endpoint.substring(0, colon);
        int port = Integer.parseInt(endpoint.substring(colon + 1));

        JedisShardInfo shardInfo = new JedisShardInfo(host, port, 2000);
        shardInfo.setSoTimeout(2000);
        List<JedisShardInfo> shards = new ArrayList<>();
        shards.add(shardInfo);
        ShardedJedisPool pool = new ShardedJedisPool(new JedisPoolConfig(), shards);
        JedisRedisNode node = new JedisRedisNode("real_redis_test", pool);
        String key = KEY_PREFIX + "k";
        String key2 = KEY_PREFIX + "k2";
        String counter = KEY_PREFIX + "counter";
        try {
            // get / set
            node.del(key);
            assertNull("键不存在必须是 null（正常结果，不是失败）", node.get(key));
            assertEquals("OK", node.set(key, "v1"));
            assertEquals("v1", node.get(key));

            // mset：两个键都写进去，值不能串
            Map<String, String> pairs = new LinkedHashMap<>();
            pairs.put(key, "v2");
            pairs.put(key2, "v3");
            assertEquals("OK", node.mset(pairs));
            assertEquals("v2", node.get(key));
            assertEquals("v3", node.get(key2));

            // incr：从 0 开始，连续两次得到 1、2
            node.del(counter);
            assertEquals(Long.valueOf(1L), node.incr(counter));
            assertEquals(Long.valueOf(2L), node.incr(counter));

            // expire：键存在返回 1
            assertEquals(Long.valueOf(1L), node.expire(counter, 60));

            // del：返回删除个数
            assertEquals(Long.valueOf(1L), node.del(key2));
            assertNull("删掉之后读不到", node.get(key2));
        } finally {
            node.del(key);
            node.del(key2);
            node.del(counter);
            node.close();
        }
    }
}
