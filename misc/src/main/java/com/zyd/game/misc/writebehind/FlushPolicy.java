package com.zyd.game.misc.writebehind;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * <b>一个模块的刷库间隔</b>：从参数取字符串 → 解析 → 夹到 {@code [min, max]} → 产出通知。
 *
 * <h2>三条口径（每个模块都一样）</h2>
 * <ul>
 *   <li><b>键不存在 → 默认值</b>：默认值就是「引入参数之前的行为」，所以不配参数时行为不变；</li>
 *   <li><b>越界 → 夹住 + WARN</b>：上限尤其重要 —— 这个间隔同时是「崩溃最多丢多久」，
 *       允许配成 1 小时等于允许关掉持久性，而页面上只显示一个数字；</li>
 *   <li><b>不是整数 → 默认值 + WARN（同一个坏值只记一次）</b>，<b>不抛</b>：
 *       本类跑在周期任务里，抛出去会让这一轮刷库被跳过，连续抛就是永不刷库
 *       （条目全留在内存、崩溃丢全部）。这与 {@code GameParams} 的「类型不对就抛」不矛盾：
 *       那条口径针对一次性决策，这里的失败后果是「丢数据」而不是「报一条配置错」。</li>
 * </ul>
 *
 * <p><b>并发</b>：{@link #intervalMs()} 可能被调度线程与状态查询同时调用；
 * 字段 {@code volatile}，通知队列 {@link ConcurrentLinkedQueue}。本仓库禁用 {@code synchronized}。
 */
public final class FlushPolicy {

    private final FlushTarget target;

    private final FlushParamSource params;

    private final ConcurrentLinkedQueue<FlushNotice> notices = new ConcurrentLinkedQueue<>();

    /** 上一次记过问题的原始值：同一个坏值每 200ms 一条 WARN 会把日志刷满。 */
    private volatile String lastReportedRaw = "";

    private volatile long lastNoticedIntervalMs;

    /**
     * @param target 被管理的目标（提供名字与间隔边界）
     * @param params 参数来源；没有参数库时传 {@link FlushParamSource#NONE}
     */
    public FlushPolicy(FlushTarget target, FlushParamSource params) {
        if (target == null) {
            throw new IllegalArgumentException("target 不能为 null");
        }
        this.target = target;
        this.params = params == null ? FlushParamSource.NONE : params;
        this.lastNoticedIntervalMs = target.defaultIntervalMs();
    }

    /**
     * 当前生效的间隔（毫秒）。<b>不抛</b>：值不合法时回默认值，并把问题放进 {@link #drainNotices()}。
     *
     * @return 已夹到 {@code [min, max]} 的间隔
     */
    public long intervalMs() {
        long min = target.minIntervalMs();
        long max = target.maxIntervalMs();
        long fallback = clamp(target.defaultIntervalMs(), min, max);

        Optional<String> raw = params.text(target.name(), FlushRegistry.INTERVAL_KEY);
        if (raw.isEmpty()) {
            noticeIfChanged(fallback);
            return fallback;
        }
        long parsed;
        try {
            parsed = Long.parseLong(raw.get().trim());
        } catch (NumberFormatException e) {
            reportOnce(raw.get(), "不是整数，按默认值 " + fallback + " 毫秒执行");
            noticeIfChanged(fallback);
            return fallback;
        }
        long clamped = clamp(parsed, min, max);
        if (clamped != parsed) {
            reportOnce(raw.get(), "越界（允许 " + min + "~" + max + " 毫秒），按 " + clamped + " 毫秒执行");
        }
        noticeIfChanged(clamped);
        return clamped;
    }

    /**
     * 取走自上次调用以来积攒的通知。
     *
     * @return 不可变列表；没有新通知时为空
     */
    public List<FlushNotice> drainNotices() {
        List<FlushNotice> drained = new ArrayList<>(2);
        FlushNotice notice;
        while ((notice = notices.poll()) != null) {
            drained.add(notice);
        }
        return drained;
    }

    private static long clamp(long value, long min, long max) {
        return Math.max(min, Math.min(max, value));
    }

    private void reportOnce(String raw, String reason) {
        if (raw.equals(lastReportedRaw)) {
            return;
        }
        lastReportedRaw = raw;
        notices.add(new FlushNotice(true, "运营参数 " + target.name() + "."
                + FlushRegistry.INTERVAL_KEY + "=" + raw + " " + reason));
    }

    private void noticeIfChanged(long intervalMs) {
        long previous = lastNoticedIntervalMs;
        if (previous == intervalMs) {
            return;
        }
        lastNoticedIntervalMs = intervalMs;
        notices.add(new FlushNotice(false, target.name() + " 刷库间隔 " + previous + "ms → " + intervalMs
                + "ms（崩溃最多丢 " + intervalMs + "ms 内的变更）"));
    }
}
