package com.zyd.game.gameserver.risk;

import com.zyd.game.gameserver.log.MainLogger;
import com.zyd.game.redis.RedisNode;
import com.zyd.game.risk.RiskSnapshotCodec;

/**
 * <b>快照轮询</b>：定时从 Redis 读一段文本，解码后发布到 {@link RiskRuntime}。
 * <h2>为什么不订阅（pub/sub）</h2>
 * 自有 {@link RedisNode} 只提供字符串读写，没有发布订阅。轮询的代价是延迟
 * （最长一个周期才生效），对「处置档位/禁用模块」这类低频变化完全可以接受；
 * 真正需要实时的是封禁，那类动作走会话踢人，不依赖本类。
 *
 * <h2>分组</h2>
 * 键是 {@code risk:snapshot:{group}}（D4）：不同区服/灰度组读不同的键，
 * 一组规则的变化不会波及另一组。组名由部署配置给出，默认 {@code default}。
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

    /** 键前缀：完整键为 {@code risk:snapshot:{group}}（定义在 {@link com.zyd.game.risk.RiskSnapshotKeys}，与决策面共用）。 */
    public static final String REDIS_KEY_PREFIX = com.zyd.game.risk.RiskSnapshotKeys.PREFIX;

    /** 默认分组。 */
    public static final String DEFAULT_GROUP = com.zyd.game.risk.RiskSnapshotKeys.DEFAULT_GROUP;

    private final RedisNode node;
    private final String key;

    public RiskSnapshotPoller(RedisNode node) {
        this(node, DEFAULT_GROUP);
    }

    /**
     * @param group 快照分组（不能为空白；区服/灰度组名）
     */
    public RiskSnapshotPoller(RedisNode node, String group) {
        if (node == null) {
            throw new IllegalArgumentException("node 不能为 null：没有 Redis 就不要启动轮询");
        }
        if (group == null || group.isBlank()) {
            throw new IllegalArgumentException("group 不能为空白");
        }
        this.node = node;
        this.key = com.zyd.game.risk.RiskSnapshotKeys.key(group);
    }

    /** 本实例轮询的完整键（运维排查用）。 */
    public String key() {
        return key;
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
