package com.zyd.game.misc.room.core;

import java.util.Map;

/**
 * 房间类型的配置快照（来自配置表，见设计 §9）。
 *
 * <p>房间在开局时持有同一个实例，运行中改配置不影响已开的对局。
 *
 * @param typeId         房间类型 id（如 {@code doudizhu-classic}）
 * @param gameType       游戏类型（与 {@link GameHandler#gameType()} 一致）
 * @param minSeats       最少开局人数
 * @param maxSeats       座位数上限
 * @param roundsPerMatch 一场比赛最多局数；{@code 0} 表示不限
 * @param timeouts       超时毫秒表：框架键见 {@link TimeoutKinds}，其余由插件自定义
 */
public record RoomType(String typeId, String gameType, int minSeats, int maxSeats, int roundsPerMatch,
                       Map<String, Long> timeouts) {

    public RoomType {
        if (typeId == null || typeId.isBlank()) {
            throw new IllegalArgumentException("typeId 不能为空");
        }
        if (gameType == null || gameType.isBlank()) {
            throw new IllegalArgumentException("gameType 不能为空");
        }
        if (minSeats < 1 || maxSeats < minSeats) {
            throw new IllegalArgumentException("座位范围非法: min=" + minSeats + " max=" + maxSeats);
        }
        if (roundsPerMatch < 0) {
            throw new IllegalArgumentException("roundsPerMatch 不能为负: " + roundsPerMatch);
        }
        timeouts = timeouts == null ? Map.of() : Map.copyOf(timeouts);
        timeouts.forEach((kind, ms) -> {
            if (kind == null || kind.isBlank()) {
                throw new IllegalArgumentException("超时种类名不能为空");
            }
            if (ms == null || ms <= 0) {
                throw new IllegalArgumentException("超时必须为正: " + kind + "=" + ms);
            }
        });
    }

    /**
     * 取某类超时的毫秒数。
     *
     * @param kind     超时种类
     * @param fallback 未配置时的默认值
     * @return 配置值或默认值
     */
    public long timeoutMs(String kind, long fallback) {
        Long ms = timeouts.get(kind);
        return ms == null ? fallback : ms;
    }
}
