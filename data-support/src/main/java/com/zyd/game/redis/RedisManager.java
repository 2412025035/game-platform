package com.zyd.game.redis;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import redis.clients.jedis.DefaultJedisClientConfig;
import redis.clients.jedis.HostAndPort;
import redis.clients.jedis.JedisPool;
import redis.clients.jedis.JedisPoolConfig;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 本进程的 Redis 节点表：<b>按别名建池、按名取节点</b>。
 *
 * <p><b>定位</b>：进程级单例，属于<b>公共基础设施层</b>（不依赖任何游戏服类型）。
 * 启动链里由消费方的组合根调用 {@link #init} 建池、关服时调用 {@link #shutdown}；
 * 领域代码按「用途」取节点（用途名见消费方自己的常量，例如 {@code misc} 的 {@code RedisNames}）。
 *
 * <p><b>并发</b>：{@link #init} / {@link #shutdown} 用类锁串行化（生命周期操作，不是热路径）；
 * 读路径走 {@link ConcurrentHashMap}，不加锁。{@code RedisNode} 本身线程安全。
 *
 * <p><b>失败语义</b>：{@link #getRedisNode} 取不到时<b>抛异常并列出已有节点</b>，不返回 null ——
 * 返回 null 的报错点会落在调用方（{@code NPE}），离「哪个用途没配」很远。
 *
 * <p><b>重复 init</b>：同名节点会被<b>替换</b>（旧池关闭），用于将来「改配置重连」；
 * 不同名的节点保留 —— 与替换前的实现一致。
 *
 * <p><b>日志器名</b>：本模块独立成 {@code com.zyd.game:redis-support} 之后，日志器名从
 * {@code com.zyd.game.gameserver.log.default} 变成 {@code com.zyd.game.redis.RedisManager}。
 * 若部署方的 log4j2 配置按旧的日志器名调级别，需要同步改（当前两处都是继承 root=INFO）。
 */
public final class RedisManager {

    private static final Logger LOG = LoggerFactory.getLogger(RedisManager.class);

    private static final RedisManager INSTANCE = new RedisManager();

    private final Map<String, RedisNode> nodes = new ConcurrentHashMap<>();

    /**
     * 串行化 {@link #init} 与 {@link #shutdown}，避免初始化建池与关服清表交叉；遵循模块禁用 {@code synchronized} 约定。
     */
    private final ReentrantLock lifecycleLock = new ReentrantLock();

    private RedisManager() {
    }

    public static RedisManager instance() {
        return INSTANCE;
    }

    /**
     * 按规格建一个<b>单实例</b>连接池。
     *
     * <p><b>为什么用 {@link JedisPool} + {@link DefaultJedisClientConfig}</b>：
     * 2.7.2 时代 {@code JedisPool} 没有读超时参数，只能用单分片 {@code ShardedJedisPool}
     * 借 {@code JedisShardInfo} 带上 {@code SoTimeout}；jedis 5.x 把 {@code ShardedJedis*}
     * 整套删了，而 {@link DefaultJedisClientConfig} 同时提供
     * {@code connectionTimeoutMillis} 与 {@code socketTimeoutMillis}
     * —— 于是<b>两个超时都能按配置原样生效</b>，语义与替换前一致：
     * <ul>
     *   <li>{@code connectionTimeoutMillis} ← {@link RedisNodeSpec#connectionTimeoutMs()}；</li>
     *   <li>{@code socketTimeoutMillis} ← {@link RedisNodeSpec#soTimeoutMs()}（<b>不是</b>用一个默认 2 秒顶上）。</li>
     * </ul>
     * 这两条必须显式传：只传一个或不传，jedis 会退回默认值，而默认值与资源库里配的
     * 4000ms 不同 —— 表现是「Redis 慢一点就从成功变超时」，配置上却看不出差别。
     *
     * <p><b>池参数</b>：{@code maxTotal} / {@code maxIdle} / {@code maxWait} / {@code testOnBorrow}
     * 一一对应 {@link RedisNodeSpec}。{@code commons-pool2 2.13.1} 用
     * {@link Duration} 表达等待上限（{@code setMaxWaitMillis} 已废弃）。
     */
    private static JedisPool createPool(RedisNodeSpec spec) {
        JedisPoolConfig config = new JedisPoolConfig();
        config.setMaxTotal(spec.maxTotal());
        config.setMaxIdle(spec.maxIdle());
        config.setMaxWait(Duration.ofMillis(spec.maxWaitMillis()));
        config.setTestOnBorrow(spec.testOnBorrow());
        DefaultJedisClientConfig clientConfig = DefaultJedisClientConfig.builder()
                .connectionTimeoutMillis(spec.connectionTimeoutMs())
                .socketTimeoutMillis(spec.soTimeoutMs())
                .database(spec.database())
                .build();
        return new JedisPool(config, new HostAndPort(spec.host(), spec.port()), clientConfig);
    }

    /**
     * 按规格建池并登记；同名节点替换（旧池关闭）。
     *
     * @throws IllegalStateException 建池失败（地址不可用等）—— 由 Jedis 抛出，原样上抛让启动失败
     */
    public void init(List<RedisNodeSpec> specs) {
        lifecycleLock.lock();
        try {
            if (specs == null) {
                throw new IllegalArgumentException("<RedisManager> specs 不能为 null");
            }
            for (RedisNodeSpec spec : specs) {
                JedisPool pool = createPool(spec);
                RedisNode previous = nodes.put(spec.name(), new JedisRedisNode(spec.name(), pool));
                if (previous != null) {
                    previous.close();
                }
            }
            LOG.info("<RedisManager> Redis 节点已就绪：nodes={}", nodes.keySet());
        } finally {
            lifecycleLock.unlock();
        }
    }

    /**
     * 按别名取节点。
     *
     * @throws IllegalStateException 该别名没有登记（配置里没启用 / 名字拼错 / 还没 init）
     */
    public RedisNode getRedisNode(String name) {
        RedisNode node = nodes.get(name);
        if (node == null) {
            throw new IllegalStateException("<RedisManager> 没有该 Redis 节点：name=" + name
                    + " 已登记=" + nodes.keySet()
                    + "。检查资源库 RedisSource 的 AliasName、redisresourceconf 的 redisSource/Source，"
                    + "以及区服配置里的 RedisNodeNames");
        }
        return node;
    }

    /**
     * 已登记的节点别名（诊断用，顺序不保证）。
     */
    public List<String> getRedisNameList() {
        return new java.util.ArrayList<>(nodes.keySet());
    }

    /**
     * 关闭全部节点并清空表。<b>幂等</b>。
     */
    public void shutdown() {
        lifecycleLock.lock();
        try {
            for (RedisNode node : nodes.values()) {
                try {
                    node.close();
                } catch (RuntimeException e) {
                    // 关服路径：一个节点关失败不能挡住其它节点，但必须留下线索。
                    LOG.warn("<RedisManager> 关闭 Redis 节点失败：node={}", node, e);
                }
            }
            nodes.clear();
        } finally {
            lifecycleLock.unlock();
        }
    }
}
