package com.zyd.game.redis;

import java.util.Map;

/**
 * 一个逻辑 Redis 节点：<b>只暴露本工程真正用到的六条命令</b>。
 *
 * <p><b>定位</b>：领域侧拿到的「按用途分好」的节点（{@code session} / {@code cache} / …），
 * 由 {@link RedisManager} 按消费方的配置建出来，领域代码再按用途取用（例如 mainserver 的
 * {@code ZoneUnitConfig#getRedisNode}）。
 * 它不是连接：每条命令从池里借一个连接、用完归还。
 *
 * <p><b>并发</b>：实现必须可被任意线程并发调用（连接来自池，节点本身不做互斥）。
 *
 * <p><b>边界</b>：不提供多 key 事务、pipeline、发布订阅 —— 现有代码没有用到；
 * 需要时在本接口上加，<b>不要</b>在调用点自己借连接绕过它（那会让连接泄漏与超时口径各写一份）。
 *
 * <p><b>失败语义</b>：Redis 不可达 / 超时一律抛运行时异常（{@code redis.clients.jedis.JedisException}
 * 及其子类），<b>不返回 null 假装成功</b> —— 由调用方决定是吞掉还是让请求失败
 * （例如 {@code RedisLock} 选择吞掉并返回「没抢到锁」）。
 * 注意 {@link #get} 对「键不存在」返回 {@code null}，那是正常结果，不是失败。
 */
public interface RedisNode {

    /** 读一个键；键不存在返回 {@code null}。 */
    String get(String key);

    /** 写一个键（无过期时间）；返回 {@code OK}。 */
    String set(String key, String value);

    /** 原子写入并设置 TTL（秒）；返回 {@code OK}。 */
    String setex(String key, String value, int seconds);

    /** 原子读取并删除；键不存在/已过期返回 {@code null}。 */
    String getDel(String key);

    /**
     * 仅当键当前值等于 {@code expected} 时，原子写入新值并刷新 TTL。
     * {@code expected == null} 表示仅当键不存在时成功（Redis 的 nil 与空串不同）。
     */
    boolean compareAndSet(String key, String expected, String newValue, int ttlSeconds);

    /** 仅当 primaryKey 的当前值等于 expected 时，原子删除 primaryKey 与 secondaryKey。 */
    boolean compareAndDeleteBoth(String primaryKey, String secondaryKey, String expected);

    /** 删一个键；返回实际删除的个数（0 或 1）。 */
    Long del(String key);

    /** 自增；键不存在时从 0 开始，返回自增后的值。 */
    Long incr(String key);

    /** 设置过期时间（秒）；返回 1 = 设置成功，0 = 键不存在。 */
    Long expire(String key, int seconds);

    /**
     * 批量写（{@code MSET}）：<b>要么全部成功、要么抛异常</b>，没有「写了一半」的返回。
     *
     * @param keyValues 键值对；不允许为空（空 Map 在 Redis 里是语法错误）
     */
    String mset(Map<String, String> keyValues);

    /**
     * 关闭本节点（释放连接池）。<b>幂等</b>；关闭后再发命令抛 {@link IllegalStateException} ——
     * 关服后还在发命令说明有人绕过了生命周期，要让它响亮失败，而不是拿到「连接池已关闭」的隐晦异常。
     */
    void close();
}
