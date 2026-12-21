package com.zyd.game.gm.risk;

import java.util.LinkedHashMap;
import java.util.Map;

import com.zyd.game.redis.RedisNode;
import com.zyd.game.risk.EntityKey;
import com.zyd.game.risk.RiskLevel;
import com.zyd.game.risk.RiskSnapshot;
import com.zyd.game.risk.RiskSnapshotCodec;
import com.zyd.game.risk.RiskSnapshotKeys;

/**
 * {@link RiskSnapshotSink} 的 Redis 实现：把本轮结论编码成快照文本后 {@code SETEX}。
 *
 * <h2>投影规则</h2>
 * <ul>
 *   <li>只发布 <b>L1..L4</b>：L5 是「送审」，它的去处是审核队列而不是运行期处置；
 *       L6 永远不会由规则产生。</li>
 *   <li>{@code u}（玩家）且 id 是数字时同时写进 {@code levels}，因为执行面的
 *       {@code RiskRuntime.levelOf(long)} 只认这个旧维度（踢人、功能门禁都走它）。</li>
 *   <li>其余实体（账号 / 设备 / IP）只写 {@code entity=} 行，由执行面按实体读取。</li>
 * </ul>
 *
 * <h2>整份替换 + TTL</h2>
 * 每轮写的是「当前状态」而不是增量：上一轮有、这一轮没有的实体会消失（回到 L0）。
 * TTL（默认 5 分钟）兜住「决策面停摆」：键过期后执行面读回空快照 = 全放行，
 * 宁可放开也不要让陈旧的限制一直挂着。
 *
 * <p><b>并发</b>：{@link RedisNode} 线程安全；本类无状态。写入方应只有一个调度线程，
 * 否则旧快照可能覆盖新快照。
 */
public final class RedisRiskSnapshotSink implements RiskSnapshotSink {

    /** 默认 TTL：覆盖多个决策周期，又不让停摆后的旧限制长期生效。 */
    public static final int DEFAULT_TTL_SECONDS = 300;

    private final RedisNode redis;
    private final String group;
    private final int ttlSeconds;

    public RedisRiskSnapshotSink(RedisNode redis, String group) {
        this(redis, group, DEFAULT_TTL_SECONDS);
    }

    /**
     * @param redis      会话 Redis 节点（与登录拒绝镜像同一实例）
     * @param group      快照分组（空白取默认组）
     * @param ttlSeconds TTL（必须为正）
     */
    public RedisRiskSnapshotSink(RedisNode redis, String group, int ttlSeconds) {
        if (redis == null) {
            throw new IllegalArgumentException("redis 不能为 null");
        }
        if (ttlSeconds <= 0) {
            throw new IllegalArgumentException("ttlSeconds 必须为正：" + ttlSeconds);
        }
        this.redis = redis;
        this.group = group == null || group.isBlank() ? RiskSnapshotKeys.DEFAULT_GROUP : group.trim();
        this.ttlSeconds = ttlSeconds;
    }

    /** 本实例发布的分组键（诊断用）。 */
    public String key() {
        return RiskSnapshotKeys.key(group);
    }

    @Override
    public void publish(java.util.List<RiskDecision> decisions, long nowMs) {
        if (decisions == null) {
            return;
        }
        Map<Long, RiskLevel> levels = new LinkedHashMap<>();
        Map<EntityKey, RiskLevel> entityLevels = new LinkedHashMap<>();
        for (RiskDecision decision : decisions) {
            RiskLevel level = toRuntimeLevel(decision == null ? null : decision.level());
            if (level == null) {
                continue;
            }
            EntityKey key = new EntityKey(decision.entityType().code(), decision.entityId());
            entityLevels.put(key, level);
            if (key.type().equals("u")) {
                try {
                    levels.put(Long.parseLong(key.id()), level);
                } catch (NumberFormatException ignored) {
                    // 非数字 id 只作为实体维度发布。
                }
            }
        }
        String text = RiskSnapshotCodec.encode(new RiskSnapshot(levels, java.util.Set.of(),
                com.zyd.game.risk.RiskWhitelist.EMPTY, entityLevels));
        redis.setex(RiskSnapshotKeys.key(group), text, ttlSeconds);
    }

    /** GM 档位（L0..L5）→ 运行期档位；L0 / L5 不发布（返回 {@code null}）。 */
    static RiskLevel toRuntimeLevel(com.zyd.game.gm.risk.RiskLevel level) {
        if (level == null) {
            return null;
        }
        return switch (level) {
            case L0, L5 -> null;
            case L1 -> RiskLevel.L1_OBSERVE;
            case L2 -> RiskLevel.L2_THROTTLE;
            case L3 -> RiskLevel.L3_RESTRICT_FEATURE;
            case L4 -> RiskLevel.L4_CHALLENGE;
        };
    }
}
