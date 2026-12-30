package com.zyd.game.risk;

import java.util.Map;
import java.util.Set;

/**
 * <b>风控状态快照</b>：某一时刻从缓存读到的完整状态，整体替换、不可变。
 *
 * <p>由 {@link RiskSnapshotCodec} 从一段文本解码；游戏服侧的轮询任务定时刷新并发布到本地运行时，
 * 读路径（守卫、模块入口）只见不可变对象，无锁。
 *
 * <p><b>唯一维度：实体档位</b>（{@code entityLevels}）。任意实体（账号 / 设备 / IP / 联盟 / 玩家）
 * 都走同一张表，类型短码与 {@link RiskEntitySignal} 一致；玩家维度用类型 {@link #TYPE_USER}，
 * {@link #levelOf(long)} 只是它的便捷读法。v1 的 {@code level=} 文本行与 {@code levels} 维度已删除。
 *
 * @param disabledFeatures 被禁用的模块
 * @param whitelist        白名单
 * @param entityLevels     实体 → 档位（缺省即 L0）
 */
public record RiskSnapshot(Set<Feature> disabledFeatures, RiskWhitelist whitelist,
                           Map<EntityKey, RiskLevel> entityLevels) {

    /** 玩家维度在实体表里的类型短码（与 GM {@code EntityType.USER} 一致）。 */
    public static final String TYPE_USER = "u";

    /** 全放行快照（缓存里没有数据时使用）。 */
    public static final RiskSnapshot EMPTY = new RiskSnapshot(Set.of(), RiskWhitelist.EMPTY, Map.of());

    public RiskSnapshot {
        disabledFeatures = disabledFeatures == null ? Set.of() : Set.copyOf(disabledFeatures);
        whitelist = whitelist == null ? RiskWhitelist.EMPTY : whitelist;
        entityLevels = entityLevels == null ? Map.of() : Map.copyOf(entityLevels);
    }

    /** 某玩家（实体类型 {@link #TYPE_USER}）的档位；不在表里即 L0。 */
    public RiskLevel levelOf(long userId) {
        return entityLevels.getOrDefault(new EntityKey(TYPE_USER, Long.toString(userId)), RiskLevel.L0_NORMAL);
    }

    /** 某实体（账号/设备/IP…）的档位；不在表里即 L0。 */
    public RiskLevel levelOf(String type, String id) {
        if (type == null || id == null) {
            return RiskLevel.L0_NORMAL;
        }
        return entityLevels.getOrDefault(new EntityKey(type, id), RiskLevel.L0_NORMAL);
    }
}
