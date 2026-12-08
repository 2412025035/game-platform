package com.zyd.game.misc.warzone;

/**
 * 一个<b>闭区间</b>的 zoneId 段：[{@code minZoneId}, {@code maxZoneId}]。
 *
 * <p><b>为什么两端都含</b>：运营说的「1~100 服」在两端口径上都是含的，
 * 用半开区间会让「100 服到底算不算」变成必须查文档才能回答的问题，
 * 而这类差一错误在活动里表现为「90 服那组的最后一个人看不到排行榜」。
 *
 * <p><b>只表达编号范围，不表达是否已开服</b>：区间写的是「打算覆盖哪些编号」，
 * 每个服是否参与由目录里的状态与开服天数决定。把两者混起来会让同一段编号
 * 在不同规则里需要维护两份不同的数字。
 *
 * @param minZoneId 区间下界（含），必须为正
 * @param maxZoneId 区间上界（含），必须大于等于下界
 */
public record ZoneIdRange(int minZoneId, int maxZoneId) {

    public ZoneIdRange {
        if (minZoneId <= 0) {
            throw new IllegalArgumentException("minZoneId 必须为正：" + minZoneId);
        }
        if (maxZoneId < minZoneId) {
            throw new IllegalArgumentException("maxZoneId 不能小于 minZoneId：" + minZoneId + "~" + maxZoneId);
        }
    }

    /** 该 zoneId 是否落在本区间（含两端）。 */
    public boolean contains(int zoneId) {
        return zoneId >= minZoneId && zoneId <= maxZoneId;
    }

    /** 两个区间是否有交集；有交集时返回一个具体 zoneId 便于报错定位，没有交集返回 -1。 */
    public int firstOverlap(ZoneIdRange other) {
        int low = Math.max(minZoneId, other.minZoneId);
        int high = Math.min(maxZoneId, other.maxZoneId);
        return low <= high ? low : -1;
    }

    @Override
    public String toString() {
        return minZoneId + "~" + maxZoneId;
    }
}
