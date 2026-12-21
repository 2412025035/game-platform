package com.zyd.game.risk;

import java.util.Map;
import java.util.Set;

/**
 * <b>风控状态快照</b>：某一时刻从缓存读到的完整状态，整体替换、不可变。
 *
 * <p>由 {@link RiskSnapshotCodec} 从一段文本解码；游戏服侧的轮询任务定时刷新并发布到本地运行时，
 * 读路径（守卫、模块入口）只见不可变对象，无锁。
 *
 * <p>两个维度并存：
 * <ul>
 *   <li>{@code levels}：玩家 id → 档位（旧维度，保持原语义，用于踢人/门禁）；</li>
 *   <li>{@code entityLevels}：任意实体（账号/设备/IP/联盟）→ 档位（新维度，用于登录准入、
 *       设备维度处置）。类型短码与 {@link RiskEntitySignal} 一致。</li>
 * </ul>
 *
 * @param levels           玩家 id → 档位（只包含被处置过的玩家；缺省即 L0）
 * @param disabledFeatures 被禁用的模块
 * @param whitelist        白名单
 * @param entityLevels     实体 → 档位（缺省即 L0）
 */
public record RiskSnapshot(Map<Long, RiskLevel> levels, Set<Feature> disabledFeatures,
                           RiskWhitelist whitelist, Map<EntityKey, RiskLevel> entityLevels) {

    /** 全放行快照（缓存里没有数据时使用）。 */
    public static final RiskSnapshot EMPTY = new RiskSnapshot(Map.of(), Set.of(), RiskWhitelist.EMPTY, Map.of());

    /**
     * 旧维度构造（无实体档位）。
     *
     * @param levels           玩家 id → 档位
     * @param disabledFeatures 被禁用的模块
     * @param whitelist        白名单
     */
    public RiskSnapshot(Map<Long, RiskLevel> levels, Set<Feature> disabledFeatures, RiskWhitelist whitelist) {
        this(levels, disabledFeatures, whitelist, Map.of());
    }

    public RiskSnapshot {
        levels = levels == null ? Map.of() : Map.copyOf(levels);
        disabledFeatures = disabledFeatures == null ? Set.of() : Set.copyOf(disabledFeatures);
        whitelist = whitelist == null ? RiskWhitelist.EMPTY : whitelist;
        entityLevels = entityLevels == null ? Map.of() : Map.copyOf(entityLevels);
    }

    /** 某玩家的档位；不在表里即 L0。 */
    public RiskLevel levelOf(long userId) {
        return levels.getOrDefault(userId, RiskLevel.L0_NORMAL);
    }

    /** 某实体（账号/设备/IP…）的档位；不在表里即 L0。 */
    public RiskLevel levelOf(String type, String id) {
        if (type == null || id == null) {
            return RiskLevel.L0_NORMAL;
        }
        return entityLevels.getOrDefault(new EntityKey(type, id), RiskLevel.L0_NORMAL);
    }

    /** 是否有任何实体档位（编码时据此决定输出 v1 还是 v2 文本）。 */
    public boolean hasEntityLevels() {
        return !entityLevels.isEmpty();
    }
}
