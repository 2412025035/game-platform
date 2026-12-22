package com.zyd.game.misc.match;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * <b>凑桌裁决（纯计算）</b>：从一批按入队时间排序的匹配意图里，挑出可以凑成一桌的玩家。
 *
 * <p><b>为什么单独一个纯计算类</b>：队列状态在 Redis ZSET（谁先入队），但「哪些人能凑一桌」
 * 是纯规则：同一房型、评分在窗口内、人数够。把这部分抽出来后可以用固定输入单测，
 * 不必起 Redis；匹配器进程重启也不影响这段判定。
 *
 * <p><b>输入顺序即优先级</b>：调用方按 ZSET score（入队时间）升序传入，
 * 本类只做一次线性扫描，先到的人优先成局。不做全局最优匹配 —— 那会让等待时长不可预测。
 *
 * <p><b>不可变</b>：无字段状态，可被任意线程并发调用。
 */
public final class Matchmaker {

    /** 默认评分区间宽度；入队评分相差超过它就不同桌。 */
    public static final int DEFAULT_RATING_WINDOW = 300;

    private Matchmaker() {
    }

    /**
     * 从候选意图里凑出一桌。
     *
     * @param candidates 按入队时间升序排列的候选（不得为 null）
     * @param roomType   目标房型（一致才同桌）
     * @param seats      每桌人数（斗地主为 3）
     * @param ratingWindow 允许的评分跨度（含端点；最大 - 最小 &lt;= 窗口）
     * @return 被选中的意图（原对象、保持传入顺序）；凑不齐返回空列表
     */
    public static <T extends MatchIntent> List<T> pickTable(List<T> candidates, String roomType,
                                                             int seats, int ratingWindow) {
        if (candidates == null || roomType == null || seats <= 0 || ratingWindow < 0) {
            throw new IllegalArgumentException("无效参数：roomType=" + roomType + " seats=" + seats
                    + " window=" + ratingWindow);
        }
        List<T> chosen = new ArrayList<>(seats);
        int minRating = 0;
        int maxRating = 0;
        for (T candidate : candidates) {
            if (candidate == null || !roomType.equals(candidate.roomType())) {
                continue;
            }
            int rating = candidate.rating();
            if (chosen.isEmpty()) {
                minRating = rating;
                maxRating = rating;
                chosen.add(candidate);
            } else {
                int newMin = Math.min(minRating, rating);
                int newMax = Math.max(maxRating, rating);
                if (newMax - (long) newMin > ratingWindow) {
                    continue;
                }
                minRating = newMin;
                maxRating = newMax;
                chosen.add(candidate);
            }
            if (chosen.size() == seats) {
                return Collections.unmodifiableList(chosen);
            }
        }
        return List.of();
    }

    /** 带默认评分区间的便捷入口。 */
    public static <T extends MatchIntent> List<T> pickTable(List<T> candidates, String roomType, int seats) {
        return pickTable(candidates, roomType, seats, DEFAULT_RATING_WINDOW);
    }

    /**
     * 按评分排序候选（仅用于展示 / 测试稳定化；不影响 FIFO 成局）。
     * 评分相同按入队时间（已在候选列表顺序里）保留原顺序。
     */
    public static <T extends MatchIntent> List<T> sortedByRating(List<T> candidates) {
        List<T> copy = new ArrayList<>(candidates);
        copy.sort(Comparator.comparingInt(MatchIntent::rating));
        return Collections.unmodifiableList(copy);
    }
}
