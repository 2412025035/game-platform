package com.zyd.game.redis;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;

import org.junit.Test;

/**
 * {@link JedisRedisNode} 的往返用例：六条命令各跑一遍。
 *
 * <h2>默认连真 Redis（读配置，不写死端口）</h2>
 * 默认从资源库 {@code redissource} 读取启用的 {@code session} 节点地址（与 mainserver 的
 * {@code RedisConfigLoader} 同一配置源，经 Surefire 注入的 {@code platform.db.properties} 连接）；
 * 本机 Redis 端口变更会同步到该表，用例自动跟随。显式
 * {@code -Dplatform.redis.endpoint=host:port} 仍可覆盖；配置缺失、读取失败或无可用节点时直接失败，
 * 不再用 {@code Assume} 跳过。
 *
 * <p>{@link RespServerDouble} 仍用于 {@link #msetRejectsEmptyMap()} 的纯本地参数校验（不发真网络命令），
 * 真 Redis 用例与替身互补，不互相替代。
 *
 * 2026-11-30 由 jedis 2.7.2 升到 5.2.0 时，正是这套用例发现「改对了没有」：<b>缺了真 Redis 就只能跳过</b>，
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
        String endpoint = resolveRedisEndpoint();
        int colon = endpoint.lastIndexOf(':');
        RedisNode node = new JedisRedisNode("real_redis_test",
                poolFor(endpoint.substring(0, colon).trim(), Integer.parseInt(endpoint.substring(colon + 1).trim())));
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

    /**
     * 默认读资源库 {@code redissource}（{@code AliasName=session}，与 mainserver 的
     * {@code RedisConfigLoader} 同一配置源）；显式 {@code -Dplatform.redis.endpoint=host:port} 仍可覆盖。
     * 配置缺失或读取失败直接抛错，不静默跳过。
     */
    private static String resolveRedisEndpoint() {
        String explicit = System.getProperty("platform.redis.endpoint");
        if (explicit != null && !explicit.isBlank()) {
            return requireHostPort(explicit.trim(), "-Dplatform.redis.endpoint");
        }
        String propsPath = System.getProperty("platform.db.properties");
        if (propsPath == null || propsPath.isBlank()) {
            throw new IllegalStateException("未提供 -Dplatform.redis.endpoint，且未注入 -Dplatform.db.properties，"
                    + "无法从资源库 redissource 读取 Redis 地址");
        }
        if (!Files.isRegularFile(Path.of(propsPath))) {
            throw new IllegalStateException("properties 文件不存在：" + propsPath);
        }
        Properties props = new Properties();
        try (InputStream in = Files.newInputStream(Path.of(propsPath))) {
            props.load(in);
        } catch (Exception e) {
            throw new IllegalStateException("读取 " + propsPath + " 失败", e);
        }
        String baseUrl = props.getProperty("url");
        if (baseUrl == null || baseUrl.isBlank()) {
            throw new IllegalStateException("properties 缺少 url：" + propsPath);
        }
        String driver = props.getProperty("driver", "org.mariadb.jdbc.Driver");
        if (driver == null || driver.isBlank()) {
            driver = "org.mariadb.jdbc.Driver";
        }
        try {
            Class.forName(driver);
        } catch (ClassNotFoundException e) {
            throw new IllegalStateException("JDBC 驱动不在 classpath：" + driver, e);
        }
        String resourceUrl = baseUrl.replaceFirst("(jdbc:mysql://[^/]+/)[^?]*", "$1resource");
        if (resourceUrl.startsWith("jdbc:mysql:") && !resourceUrl.contains("permitMysqlScheme")) {
            resourceUrl = resourceUrl + (resourceUrl.contains("?") ? "&" : "?") + "permitMysqlScheme=true";
        }
        String rawUrls;
        try (Connection connection = DriverManager.getConnection(resourceUrl,
                     props.getProperty("user"), props.getProperty("password", ""));
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT Urls FROM redissource WHERE AliasName = ? AND IsUsing = 1")) {
            statement.setString(1, "session");
            try (ResultSet resultSet = statement.executeQuery()) {
                if (!resultSet.next()) {
                    throw new IllegalStateException("资源库 redissource 缺少启用的 session 节点；"
                            + "请配置 redissource 或用 -Dplatform.redis.endpoint=host:port 覆盖");
                }
                rawUrls = resultSet.getString("Urls");
            }
        } catch (SQLException e) {
            throw new IllegalStateException("读取资源库 redissource 失败（url=" + resourceUrl
                    + "）；请检查资源库或用 -Dplatform.redis.endpoint=host:port 覆盖", e);
        }
        return requireHostPort(hostPortOf(rawUrls, "资源库 redissource.session.Urls"),
                "资源库 redissource.session.Urls");
    }

    private static String hostPortOf(String urls, String source) {
        if (urls == null || urls.isBlank()) {
            throw new IllegalStateException(source + " 为空");
        }
        if (urls.indexOf(',') >= 0) {
            throw new IllegalStateException(source + " 配置了多个地址，当前实现只支持单实例：" + urls);
        }
        String raw = urls.trim();
        int slash = raw.lastIndexOf('/');
        if (slash >= 0) {
            if (slash == raw.length() - 1) {
                throw new IllegalStateException(source + " 地址带空逻辑库编号：" + urls);
            }
            String database = raw.substring(slash + 1).trim();
            try {
                if (Integer.parseInt(database) < 0) {
                    throw new IllegalStateException(source + " 逻辑库编号不能为负：" + urls);
                }
            } catch (NumberFormatException e) {
                throw new IllegalStateException(source + " 逻辑库编号不是整数：" + urls, e);
            }
            raw = raw.substring(0, slash).trim();
        }
        return raw;
    }

    private static String requireHostPort(String endpoint, String source) {
        int colon = endpoint.lastIndexOf(':');
        if (colon <= 0 || colon == endpoint.length() - 1) {
            throw new IllegalStateException(source + " 必须是 host:port：" + endpoint);
        }
        try {
            Integer.parseInt(endpoint.substring(colon + 1).trim());
        } catch (NumberFormatException e) {
            throw new IllegalStateException(source + " 端口不是整数：" + endpoint, e);
        }
        return endpoint;
    }

    @Test
    public void atomicCasAndGetDelWorkOnRealRedis() {
        String endpoint = resolveRedisEndpoint();
        int colon = endpoint.lastIndexOf(':');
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
        String endpoint = resolveRedisEndpoint();
        int colon = endpoint.lastIndexOf(':');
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
        String endpoint = resolveRedisEndpoint();
        int colon = endpoint.lastIndexOf(':');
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
