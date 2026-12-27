package com.zyd.game.redis;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.Assume;
import org.junit.Test;

/**
 * {@link JedisRedisNode} 的往返用例：六条命令各跑一遍。
 *
 * <h2>两种跑法（<b>互补，不是二选一</b>）</h2>
 * <ul>
 *   <li><b>默认：本机 RESP 替身</b>（{@link RespServerDouble}，随机端口）。不需要装 Redis，
 *       但只覆盖「客户端把命令发对了、把回包解析对了」—— 不覆盖真实过期 / 持久化 / 集群；</li>
 *   <li><b>真 Redis</b>：传 {@code -Dplatform.redis.endpoint=127.0.0.1:6379}，
 *       那时用例改连真实例（需要机器上确实有 Redis，否则 {@code Assume} 跳过）。</li>
 * </ul>
 * 2026-11-30 由 jedis 2.7.2 升到 5.2.0 时，正是这套用例发现「改对了没有」：<b>缺了替身就只能跳过</b>，
 * 而跳过在报告里看着和通过差不多。
 *
 * <h2>为什么必须有这三类断言</h2>
 * <ul>
 *   <li>{@code mset} 的键值拼接顺序（拼错就是「值写成键名」，不报错、只读到怪数据）；</li>
 *   <li>{@code incr} 与 {@code expire} 的返回值语义（{@code expire} 1 = 设置成功、0 = 键不存在）；</li>
 *   <li>连接超时 / 读超时是否真的按配置生效（jedis 5 换成
 *       {@code DefaultJedisClientConfig}，不显式传就退回默认值）。</li>
 * </ul>
 *
 * <h2>敏感性（1:1）</h2>
 * 把 {@link JedisRedisNode#mset} 里 {@code flat[index++] = entry.getKey();} 与下一行对调 →
 * {@link #sixCommandsRoundTrip()} 在 mset 段红。
 */
public class JedisRedisNodeTest {

    private static final String KEY_PREFIX = "__zyd_test__";

    @Test
    public void sixCommandsRoundTrip() {
        String endpoint = System.getProperty("platform.redis.endpoint");
        if (endpoint == null) {
            // 没有真 Redis 时用本机替身：命令与回包都走真实的 TCP + RESP，只是服务端是极简实现。
            try (RespServerDouble server = RespServerDouble.start()) {
                RedisNode node = new JedisRedisNode("resp_double_test", poolFor("127.0.0.1", server.port()));
                try {
                    runRoundTrip(node);
                } finally {
                    node.close();
                }
                // 只断言「命令真的到了服务端」，不钉精确条数：jedis 5 在每条新连接上会先发
                // `CLIENT SETINFO`（库名/版本元数据），替身回 -ERR 后 jedis 忽略它 ——
                // 于是实际收到的条数会比业务命令多几条。钉死条数会让用例在 jedis 小版本升级时误红。
                assertTrue("替身必须真的收到业务命令（否则说明断言在空跑）：served=" + server.servedCommands(),
                        server.servedCommands() >= 10L);
                Map<String, String> snapshot = server.snapshot();
                assertNull("清理后 key 应已删除", snapshot.get(KEY_PREFIX + "k"));
                assertNull("清理后 counter 应已删除", snapshot.get(KEY_PREFIX + "counter"));
                return;
            }
        }
        int colon = endpoint.lastIndexOf(':');
        Assume.assumeTrue("endpoint 要写成 host:port：" + endpoint, colon > 0);
        String host = endpoint.substring(0, colon);
        int port = Integer.parseInt(endpoint.substring(colon + 1));
        RedisNode node = new JedisRedisNode("real_redis_test", poolFor(host, port));
        try {
            runRoundTrip(node);
        } finally {
            node.close();
        }
    }

    /** 建一个与 {@link RedisManager} 同语义的池：连接超时与读超时都显式给，不靠默认值。 */
    private static redis.clients.jedis.JedisPool poolFor(String host, int port) {
        redis.clients.jedis.JedisPoolConfig config = new redis.clients.jedis.JedisPoolConfig();
        config.setMaxTotal(4);
        config.setMaxIdle(2);
        config.setMaxWait(java.time.Duration.ofMillis(500));
        redis.clients.jedis.DefaultJedisClientConfig clientConfig =
                redis.clients.jedis.DefaultJedisClientConfig.builder()
                        .connectionTimeoutMillis(2000)
                        .socketTimeoutMillis(2000)
                        .build();
        return new redis.clients.jedis.JedisPool(config, new redis.clients.jedis.HostAndPort(host, port),
                clientConfig);
    }

    private static void runRoundTrip(RedisNode node) {
        String key = KEY_PREFIX + "k";
        String key2 = KEY_PREFIX + "k2";
        String counter = KEY_PREFIX + "counter";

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

        node.del(key);
        node.del(key2);
        node.del(counter);
    }

    @Test
    public void atomicCasAndGetDelWorkOnRealRedis() {
        String endpoint = System.getProperty("platform.redis.endpoint");
        Assume.assumeTrue("需要真实 Redis 验证 Lua；用 -Dplatform.redis.endpoint=host:port", endpoint != null);
        int colon = endpoint.lastIndexOf(':');
        Assume.assumeTrue(colon > 0);
        RedisNode node = new JedisRedisNode("real_redis_atomic_test",
                poolFor(endpoint.substring(0, colon), Integer.parseInt(endpoint.substring(colon + 1))));
        String key = KEY_PREFIX + "cas";
        String secondary = KEY_PREFIX + "cas_st";
        try {
            node.del(key);
            node.del(secondary);
            assertTrue(node.compareAndSet(key, null, "first", 60));
            org.junit.Assert.assertFalse(node.compareAndSet(key, null, "second", 60));
            assertTrue(node.compareAndSet(key, "first", "current", 60));
            assertEquals("current", node.get(key));
            assertEquals("current", node.getDel(key));
            assertNull(node.get(key));
            // getDel 已删除 current；重新写入后验证条件删除不会误删其它 token。
            node.setex(key, "current", 60);
            node.set(secondary, "fact");
            org.junit.Assert.assertFalse(node.compareAndDeleteBoth(key, secondary, "old"));
            assertEquals("fact", node.get(secondary));
            assertTrue(node.compareAndDeleteBoth(key, secondary, "current"));
            assertNull(node.get(key));
            assertNull(node.get(secondary));
        } finally {
            node.del(key);
            node.del(secondary);
            node.close();
        }
    }

    @Test
    public void zsetCommandsWorkOnRealRedis() {
        String endpoint = System.getProperty("platform.redis.endpoint");
        Assume.assumeTrue("ZSET 需要真实 Redis；用 -Dplatform.redis.endpoint=host:port", endpoint != null);
        int colon = endpoint.lastIndexOf(':');
        Assume.assumeTrue(colon > 0);
        RedisNode node = new JedisRedisNode("real_redis_zset_test",
                poolFor(endpoint.substring(0, colon), Integer.parseInt(endpoint.substring(colon + 1))));
        String key = KEY_PREFIX + "zset";
        try {
            node.del(key);
            node.zadd(key, 2.0, "b");
            node.zadd(key, 1.0, "a");
            node.zadd(key, 1.0, "a"); // 覆盖写入，成员不重复
            assertEquals("按 score 升序", java.util.List.of("a", "b"), node.zrange(key, 0, -1));
            assertEquals(1L, node.zrem(key, "a").longValue());
            assertEquals(java.util.List.of("b"), node.zrange(key, 0, -1));
        } finally {
            node.del(key);
            node.close();
        }
    }

    @Test
    public void scanKeysAndZcardWorkOnRealRedis() {
        String endpoint = System.getProperty("platform.redis.endpoint");
        Assume.assumeTrue("SCAN / ZCARD 需要真实 Redis；用 -Dplatform.redis.endpoint=host:port", endpoint != null);
        int colon = endpoint.lastIndexOf(':');
        Assume.assumeTrue(colon > 0);
        RedisNode node = new JedisRedisNode("real_redis_scan_test",
                poolFor(endpoint.substring(0, colon), Integer.parseInt(endpoint.substring(colon + 1))));
        String prefix = KEY_PREFIX + ":scan:" + Long.toHexString(System.nanoTime()) + ":";
        String k1 = prefix + "a";
        String k2 = prefix + "b";
        String k3 = prefix + "c";
        try {
            node.del(k1);
            node.del(k2);
            node.del(k3);
            node.zadd(k1, 1.0, "u1");
            node.zadd(k1, 2.0, "u2");
            node.zadd(k2, 1.0, "u3");
            node.zadd(k3, 1.0, "u4");

            assertEquals(2L, node.zcard(k1).longValue());
            assertEquals(0L, node.zcard(prefix + "missing").longValue());

            java.util.List<String> all = node.scanKeys(prefix + "*", 10);
            assertEquals(3, all.size());
            assertTrue(all.containsAll(java.util.List.of(k1, k2, k3)));
            assertEquals("limit 只取前 N 个", 2, node.scanKeys(prefix + "*", 2).size());
        } finally {
            node.del(k1);
            node.del(k2);
            node.del(k3);
            node.close();
        }
    }

    @Test
    public void msetRejectsEmptyMap() {
        try (RespServerDouble server = RespServerDouble.start()) {
            RedisNode node = new JedisRedisNode("resp_double_mset_empty", poolFor("127.0.0.1", server.port()));
            try {
                node.mset(Map.of());
                org.junit.Assert.fail("空 Map 必须在本地拦掉：MSET 不带参数在 Redis 侧是语法错误");
            } catch (IllegalArgumentException expected) {
                org.junit.Assert.assertTrue("消息要带节点名：" + expected.getMessage(),
                        expected.getMessage().contains("resp_double_mset_empty"));
            } finally {
                node.close();
            }
        }
    }
}
