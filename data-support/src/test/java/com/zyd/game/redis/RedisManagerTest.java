package com.zyd.game.redis;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.List;

import org.junit.Test;

/**
 * {@link RedisManager} 的账本语义：<b>不需要真 Redis</b>（连接池是惰性建连的）。
 *
 * <p><b>位置</b>：本用例随 Redis 客户端层一起在公共模块 {@code com.zyd.game:redis-support}
 * （2026-11-19 从 mainserver 抽离）。它不依赖任何游戏服类型，所以放在这里才能保证「公共层自己可测」。
 *
 * <h2>为什么这几条值得单独测</h2>
 * <ul>
 *   <li><b>取不到节点必须响亮失败</b>：替换前是 {@code map.get(name)} 返回 {@code null}，
 *       报错点落在调用方的 {@code NPE} 上，离「哪个用途没配」很远。这条守卫要求异常消息里
 *       带<b>请求的名字</b>与<b>去查哪三处</b>；</li>
 *   <li><b>关服后不能再发命令</b>：{@code close()} 之后再调用会拿到「连接池已关闭」这种隐晦异常，
 *       分不清是「关服顺序错了」还是「池坏了」。</li>
 * </ul>
 *
 * <h2>敏感性（1:1）</h2>
 * 把 {@link RedisManager#getRedisNode} 改回 {@code return nodes.get(name);} →
 * {@link #missingNodeFailsLoudlyInsteadOfReturningNull()} 红；
 * 去掉 {@link JedisRedisNode#borrow()} 里的 {@code closed} 判断 →
 * {@link #closedNodeRejectsFurtherCommands()} 红。
 */
public class RedisManagerTest {

    /** 指向一个不存在的端口：连接池是惰性的，构造不会连，所以这个地址只是占位。 */
    private static RedisNodeSpec spec(String name) {
        return new RedisNodeSpec(name, "127.0.0.1", 1, 2, 2, 100L, false, 200, 200);
    }

    @Test
    public void missingNodeFailsLoudlyInsteadOfReturningNull() {
        RedisManager manager = RedisManager.instance();
        try {
            manager.getRedisNode("definitely-not-registered");
            fail("取不到节点必须抛，不能返回 null —— 否则调用方拿到 NPE，看不出是「哪个用途没配」");
        } catch (IllegalStateException expected) {
            assertTrue("消息要带请求的名字：" + expected.getMessage(),
                    expected.getMessage().contains("definitely-not-registered"));
            assertTrue("消息要提示去查哪三处（RedisSource / redisSource / RedisNodeNames）：" + expected.getMessage(),
                    expected.getMessage().contains("RedisSource"));
        }
    }

    @Test
    public void initRegistersNodesAndShutdownClearsThem() {
        RedisManager manager = RedisManager.instance();
        List<RedisNodeSpec> specs = new ArrayList<>();
        specs.add(spec("session_unit_test"));
        try {
            manager.init(specs);
            assertEquals("init 之后必须能按名取到", 1, manager.getRedisNameList().size());
            assertTrue(manager.getRedisNameList().contains("session_unit_test"));
        } finally {
            manager.shutdown();
        }
        assertTrue("shutdown 之后节点表必须清空", manager.getRedisNameList().isEmpty());
        try {
            manager.getRedisNode("session_unit_test");
            fail("shutdown 之后按名取必须抛");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("session_unit_test"));
        }
    }

    @Test
    public void closedNodeRejectsFurtherCommands() {
        // 只构造池、不建连（redis 惰性连接），所以指向一个不存在的端口也能测「关闭后拒绝命令」。
        redis.clients.jedis.JedisPoolConfig config = new redis.clients.jedis.JedisPoolConfig();
        redis.clients.jedis.DefaultJedisClientConfig clientConfig =
                redis.clients.jedis.DefaultJedisClientConfig.builder()
                        .connectionTimeoutMillis(100)
                        .socketTimeoutMillis(100)
                        .build();
        JedisRedisNode node = new JedisRedisNode("unit_test_closed",
                new redis.clients.jedis.JedisPool(config,
                        new redis.clients.jedis.HostAndPort("127.0.0.1", 1), clientConfig));
        node.close();
        node.close(); // 幂等
        try {
            node.get("k");
            fail("关闭后的节点必须立刻抛，而不是抛「连接池已关闭」这种看不出关服顺序的异常");
        } catch (IllegalStateException expected) {
            assertTrue("消息要带节点名：" + expected.getMessage(), expected.getMessage().contains("unit_test_closed"));
            assertFalse("这条是「已关闭」，不是「连不上」", expected.getMessage().isEmpty());
        }
    }
}
