package com.zyd.game.gameserver.risk;

import com.zyd.game.gameserver.log.MainLogger;
import com.zyd.game.redis.RedisNode;
import com.zyd.game.risk.RiskSnapshotCodec;

/**
 * <b>快照轮询</b>：定时从 Redis 读一段文本，解码后发布到 {@link RiskRuntime}。
 *
 * <h2>为什么不订阅（pub/sub）</h2>
 * 自有 {@link RedisNode} 只提供字符串读写，没有发布订阅。轮询的代价是延迟
 * （最长一个周期才生效），对「处置档位/禁用模块」这类低频变化完全可以接受；
 * 真正需要实时的是封禁，那类动作走会话踢人，不依赖本类。
 *
 * <h2>热路径不受影响</h2>
 * 玩家请求只读 {@link RiskRuntime} 的内存快照。本类在定时线程上做 IO，
 * 与请求路径完全隔离。
 *
 * <h2>失败语义</h2>
 * Redis 读失败或文本非法时<b>保留旧快照</b>，只记 WARN：风控数据陈旧好过风控整体失效，
 * 更不该让异常把定时任务打死（调度器会静默吞掉异常）。
 */
public final class RiskSnapshotPoller implements Runnable {

    /** 缓存键：全局一份，不按玩家分。 */
    public static final String REDIS_KEY = "risk:snapshot";

    private final RedisNode node;
    private final String key;

    public RiskSnapshotPoller(RedisNode node) {
        this(node, REDIS_KEY);
    }

    public RiskSnapshotPoller(RedisNode node, String key) {
        if (node == null) {
            throw new IllegalArgumentException("node 不能为 null：没有 Redis 就不要启动轮询");
        }
        this.node = node;
        this.key = key;
    }

    @Override
    public void run() {
        String text;
        try {
            text = node.get(key);
        } catch (RuntimeException e) {
            MainLogger.defaultLog.warn("<RiskSnapshotPoller> 读缓存失败，保留旧快照。key={}", key, e);
            return;
        }
        try {
            RiskRuntime.apply(RiskSnapshotCodec.decode(text));
        } catch (RuntimeException e) {
            MainLogger.defaultLog.warn("<RiskSnapshotPoller> 快照解码失败，保留旧快照。key={}", key, e);
        }
    }
}
