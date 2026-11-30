package com.zyd.game.redis;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import redis.clients.jedis.JedisPoolConfig;
import redis.clients.jedis.JedisShardInfo;
import redis.clients.jedis.ShardedJedisPool;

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

    /** 串行化 {@link #init} 与 {@link #shutdown}，避免初始化建池与关服清表交叉；遵循模块禁用 {@code synchronized} 约定。 */
    private final ReentrantLock lifecycleLock = new ReentrantLock();

    private RedisManager() {
    }

    public static RedisManager instance() {
        return INSTANCE;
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
                ShardedJedisPool pool = createPool(spec);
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

    /** 已登记的节点别名（诊断用，顺序不保证）。 */
    public List<String> getRedisNameList() {
        return new ArrayList<>(nodes.keySet());
    }

    /** 关闭全部节点并清空表。<b>幂等</b>。 */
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

    private static ShardedJedisPool createPool(RedisNodeSpec spec) {
        JedisPoolConfig config = new JedisPoolConfig();
        config.setMaxTotal(spec.maxTotal());
        config.setMaxIdle(spec.maxIdle());
        config.setMaxWaitMillis(spec.maxWaitMillis());
        config.setTestOnBorrow(spec.testOnBorrow());
        // 用 JedisShardInfo 带上「连接超时 + 读超时」：JedisPool 的构造器没有 soTimeout，
        // 见 JedisRedisNode 的类注释（那里写了为什么不能用 JedisPool）。
        JedisShardInfo shardInfo = new JedisShardInfo(spec.host(), spec.port(), spec.connectionTimeoutMs());
        shardInfo.setSoTimeout(spec.soTimeoutMs());
        List<JedisShardInfo> shards = new ArrayList<>(1);
        shards.add(shardInfo);
        return new ShardedJedisPool(config, shards);
    }
}
