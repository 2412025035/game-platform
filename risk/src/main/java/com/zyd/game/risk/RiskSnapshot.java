package com.zyd.game.risk;

import java.util.Map;
import java.util.Set;

/**
 * <b>风控状态快照</b>：某一时刻从缓存读到的完整状态，整体替换、不可变。
 *
 * <p>由 {@link RiskSnapshotCodec} 从一段文本解码；游戏服侧的轮询任务定时刷新并发布到本地运行时，
 * 读路径（守卫、模块入口）只见不可变对象，无锁。
 *
 * @param levels           玩家 id → 档位（只包含被处置过的玩家；缺省即 L0）
 * @param disabledFeatures 被禁用的模块
 * @param whitelist        白名单
 */
public record RiskSnapshot(Map<Long, RiskLevel> levels, Set<Feature> disabledFeatures, RiskWhitelist whitelist) {

    /** 全放行快照（缓存里没有数据时使用）。 */
    public static final RiskSnapshot EMPTY = new RiskSnapshot(Map.of(), Set.of(), RiskWhitelist.EMPTY);

    public RiskSnapshot {
        levels = levels == null ? Map.of() : Map.copyOf(levels);
        disabledFeatures = disabledFeatures == null ? Set.of() : Set.copyOf(disabledFeatures);
        whitelist = whitelist == null ? RiskWhitelist.EMPTY : whitelist;
    }

    /** 某玩家的档位；不在表里即 L0。 */
    public RiskLevel levelOf(long userId) {
        return levels.getOrDefault(userId, RiskLevel.L0_NORMAL);
    }
}
