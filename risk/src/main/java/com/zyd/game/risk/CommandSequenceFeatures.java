package com.zyd.game.risk;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * <b>指令序列特征（纯计算）</b>：从「同一玩家的指令时间戳序列」算出脚本化程度的几个指标。
 *
 * <h2>算的是什么</h2>
 * <ul>
 *   <li><b>间隔均值 / 标准差 / 变异系数</b>（{@code CV = 标准差 / 均值}）：人手的间隔忽快忽慢，
 *       CV 通常偏大；脚本的间隔稳定，CV 趋近 0。</li>
 *   <li><b>周期自相关</b>（lag-1）：间隔序列与前一个间隔的相关系数。固定周期的脚本接近 1。</li>
 *   <li><b>最长近似等间隔连击</b>：与 {@code RiskFactAggregator} 相同的「±5% 或 ±20ms」判据。</li>
 *   <li><b>机械度</b> {@link Features#machineLikeness()}：0~1 的综合分，只作特征，不作处置。</li>
 * </ul>
 *
 * <h2>为什么只给特征不给结论</h2>
 * 短序列的统计量不可靠（两三个间隔也能算出很高的相关系数），挂机、连点、网速抖动
 * 都会影响数值。本类只把可复核的数字交给评分层；档位判定仍归 {@link RiskScoringRules}。
 *
 * <h2>为什么按指令分开算</h2>
 * 不同指令的合理节奏差异很大（出征 vs 建造）。混在一起算会把「正常地交替操作」
 * 误当成「机械节奏」。
 *
 * <p><b>并发</b>：无状态，纯函数。
 */
public final class CommandSequenceFeatures {

    /**
     * 一条指令事件。
     *
     * @param cmd 指令 key（非空）
     * @param tsMs 服务端收到的时间（毫秒）
     */
    public record Event(String cmd, long tsMs) {

        public Event {
            if (cmd == null || cmd.isBlank()) {
                throw new IllegalArgumentException("cmd 不能为空");
            }
        }
    }

    /**
     * 单条指令的特征。
     *
     * @param cmd               指令 key
     * @param count             事件数
     * @param meanIntervalMs    平均间隔（不足 2 个事件时为 -1）
     * @param stdevIntervalMs   间隔标准差
     * @param coefficientOfVariation 变异系数（均值为 0 时为 0）
     * @param lag1Autocorrelation 间隔序列的一阶自相关（样本不足时为 0，恒定间隔为 1）
     * @param longestRegularRun 最长近似等间隔连击（间隔个数）
     * @param machineLikeness   0~1 的机械度
     */
    public record Features(String cmd, int count, double meanIntervalMs, double stdevIntervalMs,
                           double coefficientOfVariation, double lag1Autocorrelation,
                           int longestRegularRun, double machineLikeness) {
    }

    /** 最少间隔数：低于它统计量不可靠，直接返回中性值。 */
    private static final int MIN_INTERVALS = 3;

    private CommandSequenceFeatures() {
    }

    /**
     * 计算全部指令的特征。
     *
     * @param events 事件（可乱序，内部按时间排序；可空）
     * @return 指令 → 特征，按指令 key 排序
     */
    public static Map<String, Features> analyze(List<Event> events) {
        if (events == null || events.isEmpty()) {
            return Map.of();
        }
        Map<String, List<Long>> timesByCmd = new LinkedHashMap<>();
        for (Event event : events) {
            timesByCmd.computeIfAbsent(event.cmd(), k -> new ArrayList<>()).add(event.tsMs());
        }
        Map<String, Features> result = new java.util.TreeMap<>();
        timesByCmd.forEach((cmd, times) -> result.put(cmd, featuresOf(cmd, times)));
        return java.util.Collections.unmodifiableMap(result);
    }

    private static Features featuresOf(String cmd, List<Long> times) {
        List<Long> ordered = new ArrayList<>(times);
        ordered.sort(Long::compare);
        int count = ordered.size();
        if (count < 2) {
            return new Features(cmd, count, -1, 0, 0, 0, 0, 0);
        }
        List<Long> intervals = new ArrayList<>(count - 1);
        for (int i = 1; i < count; i++) {
            intervals.add(ordered.get(i) - ordered.get(i - 1));
        }
        double mean = mean(intervals);
        double stdev = stdev(intervals, mean);
        double cv = mean <= 0 ? 0 : stdev / mean;
        int longestRun = longestRegularRun(intervals);
        if (intervals.size() < MIN_INTERVALS) {
            // 样本太少：只给事实，机械度保持中性，避免两三个间隔就判成脚本。
            return new Features(cmd, count, mean, stdev, cv, 0, longestRun, 0);
        }
        double autocorrelation = lag1Autocorrelation(intervals, mean, stdev);
        double likeness = machineLikeness(cv, autocorrelation, longestRun, intervals.size());
        return new Features(cmd, count, mean, stdev, cv, autocorrelation, longestRun, likeness);
    }

    private static double mean(List<Long> values) {
        double sum = 0;
        for (long value : values) {
            sum += value;
        }
        return sum / values.size();
    }

    private static double stdev(List<Long> values, double mean) {
        if (values.size() < 2) {
            return 0;
        }
        double sum = 0;
        for (long value : values) {
            double diff = value - mean;
            sum += diff * diff;
        }
        return Math.sqrt(sum / (values.size() - 1));
    }

    /**
     * 一阶自相关：间隔与其前一个间隔的皮尔逊相关系数。
     * 标准差为 0（完全恒定）时定义为 1：这本身就是最强的机械信号。
     */
    private static double lag1Autocorrelation(List<Long> intervals, double mean, double stdev) {
        if (intervals.size() < 2) {
            return 0;
        }
        if (stdev == 0) {
            return 1;
        }
        double sum = 0;
        for (int i = 1; i < intervals.size(); i++) {
            sum += (intervals.get(i) - mean) * (intervals.get(i - 1) - mean);
        }
        double variance = stdev * stdev * (intervals.size() - 1) / intervals.size();
        double covariance = sum / (intervals.size() - 1);
        return variance == 0 ? 1 : clamp(covariance / variance, -1, 1);
    }

    /** 与 RiskFactAggregator.similar 相同的「几乎相同」判据。 */
    private static int longestRegularRun(List<Long> intervals) {
        int best = intervals.isEmpty() ? 0 : 1;
        int run = best;
        for (int i = 1; i < intervals.size(); i++) {
            if (similar(intervals.get(i), intervals.get(i - 1))) {
                run++;
            } else {
                run = 1;
            }
            best = Math.max(best, run);
        }
        return best;
    }

    private static boolean similar(long a, long b) {
        if (a < 0 || b < 0) {
            return false;
        }
        long diff = Math.abs(a - b);
        return diff <= 20 || diff * 20L <= Math.max(a, b);
    }

    /**
     * 机械度：三个信号加权，天然落在 0~1。
     * <ul>
     *   <li>低变异（{@code 1 - min(cv, 1)}）：间隔越稳定越高；</li>
     *   <li>高自相关（{@code max(autocorrelation, 0)}）：固定周期越高；</li>
     *   <li>等间隔连击占比（{@code longestRun / 间隔数}）。</li>
     * </ul>
     */
    private static double machineLikeness(double cv, double autocorrelation, int longestRun, int intervals) {
        double stability = 1 - Math.min(cv, 1);
        double periodicity = Math.max(autocorrelation, 0);
        double runRatio = (double) longestRun / intervals;
        return clamp(0.4 * stability + 0.4 * periodicity + 0.2 * runRatio, 0, 1);
    }

    private static double clamp(double value, double min, double max) {
        return Math.max(min, Math.min(max, value));
    }
}
